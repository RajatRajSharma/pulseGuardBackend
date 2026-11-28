package com.pulseguard.backend.redis;

import com.pulseguard.backend.config.IdempotencyProperties;
import com.pulseguard.backend.port.IdempotencyResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Tests the decision logic of begin() with a fake Redis, so it runs without Docker. */
class RedisIdempotencyStoreUnitTest {

    private static final Duration IN_PROGRESS_TTL = Duration.ofMinutes(5);
    private static final Duration RESULT_TTL = Duration.ofHours(24);

    private final UUID tenant = UUID.randomUUID();
    private final String redisKey = "idem:" + tenant + ":k1";

    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private RedisIdempotencyStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        store = new RedisIdempotencyStore(redis, new IdempotencyProperties(IN_PROGRESS_TTL, RESULT_TTL));
    }

    @Test
    void claimSucceedsMeansFresh() {
        when(values.setIfAbsent(redisKey, "IN_PROGRESS", IN_PROGRESS_TTL)).thenReturn(true);

        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.Fresh());
    }

    @Test
    void claimFailsAndValueIsDoneMeansDuplicateWithTheStoredEventId() {
        UUID eventId = UUID.randomUUID();
        when(values.setIfAbsent(redisKey, "IN_PROGRESS", IN_PROGRESS_TTL)).thenReturn(false);
        when(values.get(redisKey)).thenReturn("DONE:" + eventId);

        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.Duplicate(eventId));
    }

    @Test
    void claimFailsAndValueIsInProgressMeansInProgress() {
        when(values.setIfAbsent(redisKey, "IN_PROGRESS", IN_PROGRESS_TTL)).thenReturn(false);
        when(values.get(redisKey)).thenReturn("IN_PROGRESS");

        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.InProgress());
    }

    @Test
    void keyThatExpiredBetweenTheTwoCallsIsClaimedOnTheRetry() {
        when(values.setIfAbsent(redisKey, "IN_PROGRESS", IN_PROGRESS_TTL)).thenReturn(false, true);
        when(values.get(redisKey)).thenReturn(null);

        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.Fresh());
    }

    @Test
    void keyThatKeepsVanishingGivesUpAsInProgressAfterThreeAttempts() {
        when(values.setIfAbsent(redisKey, "IN_PROGRESS", IN_PROGRESS_TTL)).thenReturn(false);
        when(values.get(redisKey)).thenReturn(null);

        assertThat(store.begin(tenant, "k1")).isEqualTo(new IdempotencyResult.InProgress());
        verify(values, times(3)).setIfAbsent(eq(redisKey), any(), any(Duration.class));
    }

    @Test
    void completeStoresTheEventIdWithTheLongTtl() {
        UUID eventId = UUID.randomUUID();

        store.complete(tenant, "k1", eventId);

        verify(values).set(redisKey, "DONE:" + eventId, RESULT_TTL);
    }

    @Test
    void abandonDeletesTheKey() {
        store.abandon(tenant, "k1");

        verify(redis).delete(redisKey);
    }
}
