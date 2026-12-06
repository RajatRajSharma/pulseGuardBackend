package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.BreakerPermit;
import com.pulseguard.backend.port.BreakerState;
import com.pulseguard.backend.port.BreakerStore;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.UUID;

/**
 * Keeps the breaker of each endpoint in a Redis hash and changes it with three Lua scripts.
 * The scripts do the real work as single atomic steps; this class sends the arguments and reads the answers.
 */
public class RedisBreakerStore implements BreakerStore {

    private final StringRedisTemplate redis;
    private final BreakerSettings settings;
    private final DefaultRedisScript<Long> acquire = script("scripts/breaker_acquire.lua", Long.class);
    private final DefaultRedisScript<String> failure = script("scripts/breaker_failure.lua", String.class);
    private final DefaultRedisScript<String> success = script("scripts/breaker_success.lua", String.class);

    public RedisBreakerStore(StringRedisTemplate redis, BreakerSettings settings) {
        this.redis = redis;
        this.settings = settings;
    }

    private static <T> DefaultRedisScript<T> script(String path, Class<T> result) {
        DefaultRedisScript<T> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(result);
        return script;
    }

    /** The {braces} keep the key in one slot if Redis Cluster is used later. */
    private static String key(UUID endpointId) {
        return "cb:{" + endpointId + "}";
    }

    @Override
    public BreakerPermit tryAcquire(UUID endpointId) {
        Long code = redis.execute(acquire, List.of(key(endpointId)), String.valueOf(settings.probeTimeout().toMillis()));
        if (code == null || code < 0 || code >= BreakerPermit.values().length) {
            throw new IllegalStateException("Unexpected answer from the breaker script: " + code);
        }
        return BreakerPermit.values()[code.intValue()];   // 0 ALLOW, 1 PROBE, 2 REJECT, as in the script
    }

    @Override
    public BreakerState recordFailure(UUID endpointId) {
        String state = redis.execute(failure, List.of(key(endpointId)),
                String.valueOf(settings.failureThreshold()),
                String.valueOf(settings.baseCooldown().toMillis()),
                String.valueOf(settings.maxCooldown().toMillis()),
                String.valueOf(settings.maxCooldown().toMillis() * 2));
        return stateOf(state);
    }

    @Override
    public BreakerState recordSuccess(UUID endpointId) {
        return stateOf(redis.execute(success, List.of(key(endpointId))));
    }

    @Override
    public void reset(UUID endpointId) {
        redis.delete(key(endpointId));
    }

    private static BreakerState stateOf(String answer) {
        return "OPEN".equals(answer) ? BreakerState.OPEN : BreakerState.CLOSED;
    }
}
