package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.RateLimitDecision;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryRateLimiterTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);

    private final AtomicLong now = new AtomicLong(1_000_000);   // a clock the test moves by hand
    private final InMemoryRateLimiter limiter = new InMemoryRateLimiter(now::get);
    private final UUID tenant = UUID.randomUUID();

    @Test
    void allowsUpToTheLimitAndCountsDown() {
        assertThat(limiter.tryAcquire(tenant, 3, MINUTE).remaining()).isEqualTo(2);
        assertThat(limiter.tryAcquire(tenant, 3, MINUTE).remaining()).isEqualTo(1);
        RateLimitDecision third = limiter.tryAcquire(tenant, 3, MINUTE);

        assertThat(third.allowed()).isTrue();
        assertThat(third.remaining()).isZero();
    }

    @Test
    void blocksAfterTheLimitAndSaysWhenASlotOpens() {
        limiter.tryAcquire(tenant, 2, MINUTE);
        now.addAndGet(10_000);
        limiter.tryAcquire(tenant, 2, MINUTE);
        now.addAndGet(20_000);

        RateLimitDecision blocked = limiter.tryAcquire(tenant, 2, MINUTE);

        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.retryAfter()).isEqualTo(Duration.ofSeconds(30));   // the first request leaves the window in 30 s
    }

    @Test
    void theWindowSlidesAsTimePasses() {
        limiter.tryAcquire(tenant, 1, MINUTE);
        assertThat(limiter.tryAcquire(tenant, 1, MINUTE).allowed()).isFalse();

        now.addAndGet(60_001);

        assertThat(limiter.tryAcquire(tenant, 1, MINUTE).allowed()).isTrue();
    }

    @Test
    void tenantsHaveSeparateBudgets() {
        limiter.tryAcquire(tenant, 1, MINUTE);

        assertThat(limiter.tryAcquire(UUID.randomUUID(), 1, MINUTE).allowed()).isTrue();
    }

    @Test
    void blockedRequestsAreNotCounted() {
        limiter.tryAcquire(tenant, 1, MINUTE);
        for (int i = 0; i < 50; i++) {
            limiter.tryAcquire(tenant, 1, MINUTE);
        }

        now.addAndGet(60_001);

        assertThat(limiter.tryAcquire(tenant, 1, MINUTE).allowed()).isTrue();
    }

    @Test
    void aLimitOfZeroBlocksEverything() {
        RateLimitDecision decision = limiter.tryAcquire(tenant, 0, MINUTE);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfter()).isEqualTo(MINUTE);
    }
}
