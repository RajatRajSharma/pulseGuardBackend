package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.RateLimitDecision;
import com.pulseguard.backend.port.RateLimiter;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Runs scripts/rate_limit.lua in Redis. The Lua script does the real work (trim, count, add)
 * as one atomic step; this class only sends the arguments and reads the answer.
 */
@Component
public class RedisSlidingWindowLimiter implements RateLimiter {

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<List> script;

    public RedisSlidingWindowLimiter(StringRedisTemplate redis) {
        this.redis = redis;
        this.script = new DefaultRedisScript<>();
        this.script.setLocation(new ClassPathResource("scripts/rate_limit.lua"));
        this.script.setResultType(List.class);
    }

    @Override
    public RateLimitDecision tryAcquire(UUID tenantId, int limit, Duration window) {
        // Step 1: one sorted set per tenant. The {braces} keep the key in one slot if Redis Cluster is used later.
        String key = "rl:{" + tenantId + "}";

        // Step 2: run the script. Spring sends EVALSHA (just the script's hash);
        //         if Redis does not know the script yet (NOSCRIPT) it sends the full script once and retries.
        List<?> result = redis.execute(script, List.of(key),
                String.valueOf(window.toMillis()),
                String.valueOf(limit),
                UUID.randomUUID().toString());          // unique member for this request

        if (result == null || result.size() != 3) {
            throw new IllegalStateException("Unexpected answer from the rate limit script: " + result);
        }

        // Step 3: read { allowed, remaining, retryAfterMs }.
        boolean allowed = ((Number) result.get(0)).longValue() == 1;
        long remaining = ((Number) result.get(1)).longValue();
        long retryAfterMs = ((Number) result.get(2)).longValue();
        return new RateLimitDecision(allowed, remaining, Duration.ofMillis(retryAfterMs));
    }
}
