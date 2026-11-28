package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.RateLimitDecision;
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
class RedisSlidingWindowLimiterTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    private StringRedisTemplate template;
    private RedisSlidingWindowLimiter limiter;
    private final UUID tenant = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        template.getConnectionFactory().getConnection().serverCommands().flushAll();   // every test starts with an empty Redis

        limiter = new RedisSlidingWindowLimiter(template);
    }

    @Test
    void requestsUpToTheLimitAreAllowedAndRemainingCountsDown() {
        assertThat(limiter.tryAcquire(tenant, 3, MINUTE).remaining()).isEqualTo(2);
        assertThat(limiter.tryAcquire(tenant, 3, MINUTE).remaining()).isEqualTo(1);

        RateLimitDecision third = limiter.tryAcquire(tenant, 3, MINUTE);

        assertThat(third.allowed()).isTrue();
        assertThat(third.remaining()).isZero();
    }

    @Test
    void theRequestAfterTheLimitIsBlockedWithARetryAfter() {
        for (int i = 0; i < 3; i++) {
            limiter.tryAcquire(tenant, 3, MINUTE);
        }

        RateLimitDecision blocked = limiter.tryAcquire(tenant, 3, MINUTE);

        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.remaining()).isZero();
        assertThat(blocked.retryAfter()).isPositive().isLessThanOrEqualTo(MINUTE);
    }

    @Test
    void aBlockedRequestDoesNotUseUpMoreBudget() {
        limiter.tryAcquire(tenant, 1, MINUTE);
        limiter.tryAcquire(tenant, 1, MINUTE);
        limiter.tryAcquire(tenant, 1, MINUTE);

        assertThat(template.opsForZSet().zCard("rl:{" + tenant + "}")).isEqualTo(1);
    }

    @Test
    void tenantsHaveSeparateBudgets() {
        limiter.tryAcquire(tenant, 1, MINUTE);

        assertThat(limiter.tryAcquire(tenant, 1, MINUTE).allowed()).isFalse();
        assertThat(limiter.tryAcquire(UUID.randomUUID(), 1, MINUTE).allowed()).isTrue();
    }

    @Test
    void theWindowSlidesSoOldRequestsStopCounting() throws Exception {
        Duration shortWindow = Duration.ofMillis(500);
        limiter.tryAcquire(tenant, 2, shortWindow);
        limiter.tryAcquire(tenant, 2, shortWindow);
        assertThat(limiter.tryAcquire(tenant, 2, shortWindow).allowed()).isFalse();

        Thread.sleep(700);

        assertThat(limiter.tryAcquire(tenant, 2, shortWindow).allowed()).isTrue();
    }

    @Test
    void aLimitOfZeroBlocksEverything() {
        RateLimitDecision decision = limiter.tryAcquire(tenant, 0, MINUTE);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfter()).isEqualTo(MINUTE);
    }

    @Test
    void theKeyExpiresSoQuietTenantsCleanThemselvesUp() {
        limiter.tryAcquire(tenant, 5, MINUTE);

        Long ttlMs = template.getExpire("rl:{" + tenant + "}", TimeUnit.MILLISECONDS);

        assertThat(ttlMs).isBetween(1L, MINUTE.toMillis());
    }

    @Test
    void thousandParallelCallsNeverLetMoreThanTheLimitThrough() throws Exception {
        int limit = 100;
        int calls = 1000;
        ExecutorService pool = Executors.newFixedThreadPool(50);
        CountDownLatch startTogether = new CountDownLatch(1);

        List<Future<Boolean>> futures = new ArrayList<>();
        for (int i = 0; i < calls; i++) {
            futures.add(pool.submit(() -> {
                startTogether.await();                       // all workers wait here, then fire at once
                return limiter.tryAcquire(tenant, limit, MINUTE).allowed();
            }));
        }
        startTogether.countDown();

        int allowed = 0;
        for (Future<Boolean> future : futures) {
            if (future.get(30, TimeUnit.SECONDS)) allowed++;
        }
        pool.shutdown();

        assertThat(allowed).isLessThanOrEqualTo(limit);      // never over the limit
        assertThat(allowed).isEqualTo(limit);                // and no request is wrongly refused while budget remained
    }
}
