package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.BreakerPermit;
import com.pulseguard.backend.port.BreakerState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Runs the three Lua scripts against a real Redis. Needs Docker. */
@Testcontainers
class RedisBreakerStoreTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    private static final int THRESHOLD = 3;
    private static final Duration COOLDOWN = Duration.ofMillis(300);

    private StringRedisTemplate template;
    private RedisBreakerStore store;
    private final UUID endpoint = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        template.getConnectionFactory().getConnection().serverCommands().flushAll();

        store = new RedisBreakerStore(template, new BreakerSettings(THRESHOLD, COOLDOWN, Duration.ofSeconds(5), Duration.ofSeconds(30)));
    }

    private String key() {
        return "cb:{" + endpoint + "}";
    }

    private Object field(String name) {
        return template.opsForHash().get(key(), name);
    }

    private void openIt() {
        for (int i = 0; i < THRESHOLD; i++) {
            store.recordFailure(endpoint);
        }
    }

    private void waitForCooldown() {
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                .until(() -> store.tryAcquire(endpoint) != BreakerPermit.REJECT);
    }

    @Test
    void anEndpointNobodyHasFailedIsAllowed() {
        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.ALLOW);
    }

    @Test
    void staysClosedBelowTheThresholdAndOpensAtIt() {
        for (int i = 0; i < THRESHOLD - 1; i++) {
            store.recordFailure(endpoint);
        }
        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.ALLOW);

        store.recordFailure(endpoint);

        assertThat(field("state")).isEqualTo("OPEN");
        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.REJECT);
    }

    @Test
    void aSuccessBreaksTheRunOfFailures() {
        store.recordFailure(endpoint);
        store.recordFailure(endpoint);
        store.recordSuccess(endpoint);
        store.recordFailure(endpoint);
        store.recordFailure(endpoint);

        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.ALLOW);   // 2 in a row, not 4
    }

    @Test
    void afterTheCooldownExactlyOneOfManyRacingWorkersGetsTheProbe() throws Exception {
        openIt();
        Thread.sleep(COOLDOWN.toMillis() + 100);

        int workers = 50;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<BreakerPermit>> answers = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            for (int i = 0; i < workers; i++) {
                answers.add(pool.submit(() -> {
                    start.await();
                    return store.tryAcquire(endpoint);
                }));
            }
            start.countDown();
            List<BreakerPermit> permits = new ArrayList<>();
            for (Future<BreakerPermit> answer : answers) {
                permits.add(answer.get());
            }

            assertThat(permits.stream().filter(p -> p == BreakerPermit.PROBE)).hasSize(1);
            assertThat(permits.stream().filter(p -> p == BreakerPermit.REJECT)).hasSize(workers - 1);
        }
        assertThat(field("state")).isEqualTo("HALF_OPEN");
    }

    @Test
    void aSuccessfulProbeClosesTheBreakerAndForgetsEverything() {
        openIt();
        waitForCooldown();                                   // this call was the probe

        store.recordSuccess(endpoint);

        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.ALLOW);
        assertThat(template.hasKey(key())).isFalse();
    }

    @Test
    void aFailedProbeOpensAgainWithADoubledCooldown() {
        openIt();
        assertThat(field("cooldownMs")).isEqualTo(String.valueOf(COOLDOWN.toMillis()));
        waitForCooldown();

        store.recordFailure(endpoint);

        assertThat(field("state")).isEqualTo("OPEN");
        assertThat(field("cooldownMs")).isEqualTo(String.valueOf(COOLDOWN.toMillis() * 2));
        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.REJECT);
    }

    @Test
    void theCooldownNeverGrowsBeyondTheMaximum() {
        BreakerSettings settings = new BreakerSettings(1, Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofSeconds(30));
        RedisBreakerStore capped = new RedisBreakerStore(template, settings);
        capped.recordFailure(endpoint);                      // open, 100 ms
        for (int i = 0; i < 3; i++) {
            await().atMost(Duration.ofSeconds(5)).until(() -> capped.tryAcquire(endpoint) == BreakerPermit.PROBE);
            capped.recordFailure(endpoint);                  // 200 ms, then 250, then 250
        }

        assertThat(field("cooldownMs")).isEqualTo("250");
    }

    @Test
    void whileAProbeIsOutEveryoneElseIsRejected() {
        openIt();
        waitForCooldown();                                   // probe is out

        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.REJECT);
        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.REJECT);
    }

    @Test
    void aProbeThatNeverReportsBackIsGivenUpAfterTheProbeTimeout() throws Exception {
        BreakerSettings settings = new BreakerSettings(1, Duration.ofMillis(100), Duration.ofSeconds(5), Duration.ofMillis(300));
        RedisBreakerStore quick = new RedisBreakerStore(template, settings);
        quick.recordFailure(endpoint);
        await().atMost(Duration.ofSeconds(5)).until(() -> quick.tryAcquire(endpoint) == BreakerPermit.PROBE);
        assertThat(quick.tryAcquire(endpoint)).isEqualTo(BreakerPermit.REJECT);

        Thread.sleep(400);                                   // the first probe's worker crashed

        assertThat(quick.tryAcquire(endpoint)).isEqualTo(BreakerPermit.PROBE);
    }

    @Test
    void lateResultsOfCallsThatStartedBeforeTheBreakerOpenedChangeNothing() {
        openIt();
        String openedAt = String.valueOf(field("openedAt"));

        store.recordFailure(endpoint);                       // late failure: no new trip, no longer cooldown
        store.recordSuccess(endpoint);                       // late success: must not close an open breaker

        assertThat(field("state")).isEqualTo("OPEN");
        assertThat(String.valueOf(field("openedAt"))).isEqualTo(openedAt);
        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.REJECT);
    }

    @Test
    void theReportsAnswerWithTheStateAfterTheResult() {
        for (int i = 0; i < THRESHOLD - 1; i++) {
            assertThat(store.recordFailure(endpoint)).isEqualTo(BreakerState.CLOSED);
        }
        assertThat(store.recordFailure(endpoint)).isEqualTo(BreakerState.OPEN);
        assertThat(store.recordSuccess(endpoint)).isEqualTo(BreakerState.OPEN);      // late success while open
        waitForCooldown();
        assertThat(store.recordSuccess(endpoint)).isEqualTo(BreakerState.CLOSED);    // the probe worked
    }

    @Test
    void resetForgetsEverythingSoTheEndpointStartsClosed() {
        openIt();

        store.reset(endpoint);

        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.ALLOW);
        assertThat(template.hasKey(key())).isFalse();
    }

    @Test
    void endpointsAreIndependent() {
        UUID other = UUID.randomUUID();
        openIt();

        assertThat(store.tryAcquire(other)).isEqualTo(BreakerPermit.ALLOW);
    }

    @Test
    void theKeyExpiresSoAnEndpointNobodyCallsAnyMoreCleansItselfUp() {
        openIt();

        Long ttl = template.getExpire(key());

        assertThat(ttl).isPositive();                        // twice the maximum cooldown, 10 s in this test
    }
}
