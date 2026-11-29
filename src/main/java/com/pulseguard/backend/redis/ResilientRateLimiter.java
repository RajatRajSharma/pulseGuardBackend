package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.RateLimitDecision;
import com.pulseguard.backend.port.RateLimiter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The limiter the rest of the app uses. It tries Redis first. If Redis fails it "fails open": it uses the
 * in-memory limiter instead of refusing everyone, because losing a customer's event is worse than
 * letting a few extra requests through for a while.
 */
@Slf4j
@Primary
@Component
public class ResilientRateLimiter implements RateLimiter {

    private final RedisSlidingWindowLimiter redisLimiter;
    private final InMemoryRateLimiter fallbackLimiter;
    private final Counter fallbackCount;
    private final AtomicBoolean usingFallback = new AtomicBoolean(false);   // so the log shows only the switch, not every request

    public ResilientRateLimiter(RedisSlidingWindowLimiter redisLimiter,
                                InMemoryRateLimiter fallbackLimiter,
                                MeterRegistry meters) {
        this.redisLimiter = redisLimiter;
        this.fallbackLimiter = fallbackLimiter;
        this.fallbackCount = meters.counter("pulseguard.ratelimiter.fallback");
    }

    @Override
    public RateLimitDecision tryAcquire(UUID tenantId, int limit, Duration window) {
        try {
            // Step 1: normal path, Redis decides for all servers together.
            RateLimitDecision decision = redisLimiter.tryAcquire(tenantId, limit, window);
            if (usingFallback.compareAndSet(true, false)) {
                log.info("Redis rate limiter is working again");
            }
            return decision;
        } catch (RuntimeException e) {
            // Step 2: Redis failed. Log once when we switch, count every use, and decide locally.
            if (usingFallback.compareAndSet(false, true)) {
                log.warn("Redis rate limiter failed, using the in-memory fallback: {}", e.toString());
            }
            fallbackCount.increment();
            return fallbackLimiter.tryAcquire(tenantId, limit, window);
        }
    }
}
