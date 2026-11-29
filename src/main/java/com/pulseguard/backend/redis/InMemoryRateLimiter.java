package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.RateLimitDecision;
import com.pulseguard.backend.port.RateLimiter;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.LongSupplier;

/**
 * Same sliding window as the Redis limiter, but kept in this server's memory.
 * It only knows this server's requests, so with N servers a tenant can send up to N times its limit.
 * That is acceptable for the short time Redis is down.
 */
@Component
public class InMemoryRateLimiter implements RateLimiter {

    private final LongSupplier clockMillis;
    private final ConcurrentMap<UUID, Deque<Long>> requestTimesByTenant = new ConcurrentHashMap<>();

    public InMemoryRateLimiter() {
        this(System::currentTimeMillis);
    }

    InMemoryRateLimiter(LongSupplier clockMillis) {   // tests pass their own clock
        this.clockMillis = clockMillis;
    }

    @Override
    public RateLimitDecision tryAcquire(UUID tenantId, int limit, Duration window) {
        long now = clockMillis.getAsLong();
        long windowMillis = window.toMillis();
        Deque<Long> times = requestTimesByTenant.computeIfAbsent(tenantId, id -> new ArrayDeque<>());

        synchronized (times) {   // one tenant's window is changed by one thread at a time
            // Step 1: forget requests that left the window.
            while (!times.isEmpty() && times.peekFirst() <= now - windowMillis) {
                times.pollFirst();
            }

            // Step 2: room left -> record this request and allow it.
            if (times.size() < limit) {
                times.addLast(now);
                return new RateLimitDecision(true, limit - times.size(), Duration.ZERO);
            }

            // Step 3: full -> a slot opens when the oldest request leaves the window.
            long retryAfterMillis = times.isEmpty() ? windowMillis : times.peekFirst() + windowMillis - now;
            return new RateLimitDecision(false, 0, Duration.ofMillis(Math.max(1, retryAfterMillis)));
        }
    }
}
