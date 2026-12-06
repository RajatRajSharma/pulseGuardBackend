package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.BreakerPermit;
import com.pulseguard.backend.port.BreakerState;
import com.pulseguard.backend.port.BreakerStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The breaker store the rest of the app uses. If Redis fails it "fails open": every call is allowed, as if
 * the breaker did not exist. The breaker only protects receivers and our own threads; losing it for a while is
 * better than refusing every delivery. Timeouts and retries still limit the damage.
 */
@Slf4j
@Primary
@Component
public class ResilientBreakerStore implements BreakerStore {

    private final BreakerStore redisStore;
    private final Counter failOpenCount;
    private final AtomicBoolean failingOpen = new AtomicBoolean(false);   // so the log shows only the switch, not every call

    public ResilientBreakerStore(StringRedisTemplate redis, BreakerSettings settings, MeterRegistry meters) {
        this(new RedisBreakerStore(redis, settings), meters);
    }

    ResilientBreakerStore(BreakerStore redisStore, MeterRegistry meters) {
        this.redisStore = redisStore;
        this.failOpenCount = meters.counter("pulseguard.breaker.fail-open");
    }

    @Override
    public BreakerPermit tryAcquire(UUID endpointId) {
        try {
            BreakerPermit permit = redisStore.tryAcquire(endpointId);
            if (failingOpen.compareAndSet(true, false)) {
                log.info("Redis circuit breaker is working again");
            }
            return permit;
        } catch (RuntimeException e) {
            failOpen(e);
            return BreakerPermit.ALLOW;
        }
    }

    @Override
    public BreakerState recordFailure(UUID endpointId) {
        try {
            return redisStore.recordFailure(endpointId);
        } catch (RuntimeException e) {
            failOpen(e);
            return BreakerState.CLOSED;   // unknown, so nothing is paused because of it
        }
    }

    @Override
    public BreakerState recordSuccess(UUID endpointId) {
        try {
            return redisStore.recordSuccess(endpointId);
        } catch (RuntimeException e) {
            failOpen(e);
            return BreakerState.OPEN;     // unknown, so the endpoint is not marked healthy because of it
        }
    }

    @Override
    public void reset(UUID endpointId) {
        try {
            redisStore.reset(endpointId);
        } catch (RuntimeException e) {
            failOpen(e);
        }
    }

    private void failOpen(RuntimeException e) {
        if (failingOpen.compareAndSet(false, true)) {
            log.warn("Redis circuit breaker failed, allowing every call: {}", e.toString());
        }
        failOpenCount.increment();
    }
}
