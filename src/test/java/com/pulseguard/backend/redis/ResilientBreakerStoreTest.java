package com.pulseguard.backend.redis;

import com.pulseguard.backend.port.BreakerPermit;
import com.pulseguard.backend.port.BreakerState;
import com.pulseguard.backend.port.BreakerStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResilientBreakerStoreTest {

    private final BreakerStore redis = mock(BreakerStore.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ResilientBreakerStore store = new ResilientBreakerStore(redis, meters);
    private final UUID endpoint = UUID.randomUUID();

    @Test
    void passesTheAnswerOfRedisThrough() {
        when(redis.tryAcquire(endpoint)).thenReturn(BreakerPermit.REJECT);

        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.REJECT);
        assertThat(meters.counter("pulseguard.breaker.fail-open").count()).isZero();
    }

    @Test
    void whenRedisFailsEveryCallIsAllowed() {
        when(redis.tryAcquire(endpoint)).thenThrow(new IllegalStateException("redis down"));

        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.ALLOW);
        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.ALLOW);
        assertThat(meters.counter("pulseguard.breaker.fail-open").count()).isEqualTo(2);
    }

    @Test
    void whenRedisFailsReportingDoesNotThrow() {
        org.mockito.Mockito.doThrow(new IllegalStateException("redis down")).when(redis).recordFailure(endpoint);
        org.mockito.Mockito.doThrow(new IllegalStateException("redis down")).when(redis).recordSuccess(endpoint);

        assertThatCode(() -> store.recordFailure(endpoint)).doesNotThrowAnyException();
        assertThatCode(() -> store.recordSuccess(endpoint)).doesNotThrowAnyException();
        assertThat(meters.counter("pulseguard.breaker.fail-open").count()).isEqualTo(2);
    }

    @Test
    void reportsGoToRedisWhenItWorks() {
        store.recordFailure(endpoint);
        store.recordSuccess(endpoint);

        verify(redis).recordFailure(endpoint);
        verify(redis).recordSuccess(endpoint);
    }

    @Test
    void reportsReturnTheStateRedisAnswered() {
        when(redis.recordFailure(endpoint)).thenReturn(BreakerState.OPEN);
        when(redis.recordSuccess(endpoint)).thenReturn(BreakerState.CLOSED);

        assertThat(store.recordFailure(endpoint)).isEqualTo(BreakerState.OPEN);
        assertThat(store.recordSuccess(endpoint)).isEqualTo(BreakerState.CLOSED);
    }

    @Test
    void whenRedisFailsNothingIsPausedAndNothingIsMarkedHealthy() {
        when(redis.recordFailure(endpoint)).thenThrow(new IllegalStateException("redis down"));
        when(redis.recordSuccess(endpoint)).thenThrow(new IllegalStateException("redis down"));

        assertThat(store.recordFailure(endpoint)).isEqualTo(BreakerState.CLOSED);   // no transition to PAUSED
        assertThat(store.recordSuccess(endpoint)).isEqualTo(BreakerState.OPEN);     // no transition back to ACTIVE
    }

    @Test
    void resetGoesToRedisAndNeverThrows() {
        store.reset(endpoint);
        verify(redis).reset(endpoint);

        org.mockito.Mockito.doThrow(new IllegalStateException("redis down")).when(redis).reset(endpoint);
        assertThatCode(() -> store.reset(endpoint)).doesNotThrowAnyException();
    }

    @Test
    void afterRedisComesBackTheBreakerIsUsedAgain() {
        when(redis.tryAcquire(endpoint))
                .thenThrow(new IllegalStateException("redis down"))
                .thenReturn(BreakerPermit.REJECT);

        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.ALLOW);
        assertThat(store.tryAcquire(endpoint)).isEqualTo(BreakerPermit.REJECT);
    }
}
