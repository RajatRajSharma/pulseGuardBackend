package com.pulseguard.backend.redis;

import com.pulseguard.backend.config.IdempotencyProperties;
import com.pulseguard.backend.port.IdempotencyResult;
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
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class RedisIdempotencyStoreTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    private StringRedisTemplate template;
    private RedisIdempotencyStore store;
    private final UUID tenant = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        template.getConnectionFactory().getConnection().serverCommands().flushAll();   // every test starts with an empty Redis

        store = new RedisIdempotencyStore(template,
                new IdempotencyProperties(Duration.ofMinutes(5), Duration.ofHours(24)));
    }

    @Test
    void firstUseOfAKeyIsFresh() {
        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.Fresh());
    }

    @Test
    void sameKeyAgainBeforeCompletionIsInProgress() {
        store.begin(tenant, "k1");

        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.InProgress());
    }

    @Test
    void sameKeyAfterCompletionIsADuplicateWithTheOriginalEventId() {
        UUID eventId = UUID.randomUUID();
        store.begin(tenant, "k1");
        store.complete(tenant, "k1", eventId);

        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.Duplicate(eventId));
        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.Duplicate(eventId));
    }

    @Test
    void abandonedKeyCanBeUsedAgain() {
        store.begin(tenant, "k1");
        store.abandon(tenant, "k1");

        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.Fresh());
    }

    @Test
    void sameKeyTextForTwoTenantsDoesNotCollide() {
        store.begin(tenant, "k1");

        assertThat(store.begin(UUID.randomUUID(), "k1")).isEqualTo(new IdempotencyResult.Fresh());
    }

    @Test
    void keysAlwaysExpireSoACrashedRequestCannotLockAKeyForever() {
        UUID eventId = UUID.randomUUID();
        String redisKey = "idem:" + tenant + ":k1";

        store.begin(tenant, "k1");
        assertThat(template.getExpire(redisKey, TimeUnit.SECONDS)).isBetween(1L, 300L);   // IN_PROGRESS: about 5 min

        store.complete(tenant, "k1", eventId);
        assertThat(template.getExpire(redisKey, TimeUnit.SECONDS)).isGreaterThan(300L);   // DONE: about 24 h
    }

    @Test
    void manyRequestsAtTheSameTimeOnlyOneIsFresh() throws Exception {
        int requests = 20;
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        CountDownLatch startTogether = new CountDownLatch(1);

        List<Future<IdempotencyResult>> futures = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            futures.add(pool.submit(() -> {
                startTogether.await();                       // all threads wait here, then fire at once
                return store.begin(tenant, "same-key");
            }));
        }
        startTogether.countDown();

        long fresh = 0;
        long inProgress = 0;
        for (Future<IdempotencyResult> future : futures) {
            IdempotencyResult result = future.get(10, TimeUnit.SECONDS);
            if (result instanceof IdempotencyResult.Fresh) fresh++;
            if (result instanceof IdempotencyResult.InProgress) inProgress++;
        }
        pool.shutdown();

        assertThat(fresh).isEqualTo(1);
        assertThat(inProgress).isEqualTo(requests - 1);
    }
}
