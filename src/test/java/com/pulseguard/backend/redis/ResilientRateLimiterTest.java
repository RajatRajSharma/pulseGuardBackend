package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.RateLimitDecision;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResilientRateLimiterTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);

    private final UUID tenant = UUID.randomUUID();
    private RedisSlidingWindowLimiter redis;
    private SimpleMeterRegistry meters;
    private ResilientRateLimiter limiter;

    @BeforeEach
    void setUp() {
        redis = mock(RedisSlidingWindowLimiter.class);
        meters = new SimpleMeterRegistry();
        limiter = new ResilientRateLimiter(redis, new InMemoryRateLimiter(), meters);
    }

    @Test
    void usesRedisWhenItWorks() {
        RateLimitDecision fromRedis = new RateLimitDecision(false, 0, Duration.ofSeconds(9));
        when(redis.tryAcquire(any(), anyInt(), any())).thenReturn(fromRedis);

        assertThat(limiter.tryAcquire(tenant, 5, MINUTE)).isEqualTo(fromRedis);
        assertThat(meters.counter("pulseguard.ratelimiter.fallback").count()).isZero();
    }

    @Test
    void failsOpenWhenRedisIsDown() {
        when(redis.tryAcquire(any(), anyInt(), any())).thenThrow(new RedisConnectionFailureException("redis is down"));

        RateLimitDecision decision = limiter.tryAcquire(tenant, 5, MINUTE);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.remaining()).isEqualTo(4);
        assertThat(meters.counter("pulseguard.ratelimiter.fallback").count()).isEqualTo(1);
    }

    @Test
    void theFallbackStillEnforcesTheLimitOnThisServer() {
        when(redis.tryAcquire(any(), anyInt(), any())).thenThrow(new RedisConnectionFailureException("redis is down"));

        limiter.tryAcquire(tenant, 2, MINUTE);
        limiter.tryAcquire(tenant, 2, MINUTE);
        RateLimitDecision third = limiter.tryAcquire(tenant, 2, MINUTE);

        assertThat(third.allowed()).isFalse();
        assertThat(meters.counter("pulseguard.ratelimiter.fallback").count()).isEqualTo(3);
    }

    @Test
    void goesBackToRedisAsSoonAsItRecovers() {
        RateLimitDecision fromRedis = new RateLimitDecision(true, 77, Duration.ZERO);
        when(redis.tryAcquire(any(), anyInt(), any()))
                .thenThrow(new RedisConnectionFailureException("redis is down"))
                .thenReturn(fromRedis);

        limiter.tryAcquire(tenant, 5, MINUTE);   // fallback

        assertThat(limiter.tryAcquire(tenant, 5, MINUTE)).isEqualTo(fromRedis);
    }
}
