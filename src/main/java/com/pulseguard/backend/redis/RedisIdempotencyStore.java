package com.pulseguard.backend.redis;

import com.pulseguard.backend.config.IdempotencyProperties;
import com.pulseguard.backend.port.IdempotencyResult;
import com.pulseguard.backend.port.IdempotencyStore;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Redis layout: one string per key.
 * <pre>
 *   idem:{tenantId}:{key}  =  "IN_PROGRESS"        (expires after inProgressTtl)
 *                          =  "DONE:{eventId}"     (expires after resultTtl)
 * </pre>
 */
@Component
public class RedisIdempotencyStore implements IdempotencyStore {

    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String DONE_PREFIX = "DONE:";

    // The marker can expire between our two Redis calls in begin(); a few retries cover that rare gap.
    private static final int MAX_ATTEMPTS = 3;

    private final StringRedisTemplate redis;
    private final IdempotencyProperties properties;

    public RedisIdempotencyStore(StringRedisTemplate redis, IdempotencyProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    @Override
    public IdempotencyResult begin(UUID tenantId, String key) {
        String redisKey = redisKey(tenantId, key);

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            // Step 1: try to claim the key. This is one atomic command: SET key IN_PROGRESS NX EX <ttl>
            //         NX = "only if it does not exist yet", so of two simultaneous requests exactly one wins.
            Boolean claimed = redis.opsForValue().setIfAbsent(redisKey, IN_PROGRESS, properties.inProgressTtl());
            if (Boolean.TRUE.equals(claimed)) {
                return new IdempotencyResult.Fresh();
            }

            // Step 2: someone else already has the key. Read what they stored.
            String current = redis.opsForValue().get(redisKey);

            // Step 3: the key vanished between step 1 and step 2 (it expired or was abandoned). Try to claim it again.
            if (current == null) {
                continue;
            }

            // Step 4: finished earlier -> duplicate, hand back the original event id.
            if (current.startsWith(DONE_PREFIX)) {
                UUID originalEventId = UUID.fromString(current.substring(DONE_PREFIX.length()));
                return new IdempotencyResult.Duplicate(originalEventId);
            }

            // Step 5: still IN_PROGRESS -> another request is working on it right now.
            return new IdempotencyResult.InProgress();
        }
        return new IdempotencyResult.InProgress();
    }

    @Override
    public void complete(UUID tenantId, String key, UUID eventId) {
        // Replace IN_PROGRESS with the result and switch to the long result TTL.
        redis.opsForValue().set(redisKey(tenantId, key), DONE_PREFIX + eventId, properties.resultTtl());
    }

    @Override
    public void abandon(UUID tenantId, String key) {
        // Processing failed: delete the marker so the client's retry is treated as Fresh.
        redis.delete(redisKey(tenantId, key));
    }

    private String redisKey(UUID tenantId, String key) {
        return "idem:" + tenantId + ":" + key;
    }
}
