package com.pulseguard.backend.service;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.dto.request.EventRequest;
import com.pulseguard.backend.exception.BadRequestException;
import com.pulseguard.backend.exception.ConflictException;
import com.pulseguard.backend.exception.RateLimitedException;
import com.pulseguard.backend.exception.ServiceUnavailableException;
import com.pulseguard.backend.port.EventPublisher;
import com.pulseguard.backend.port.IdempotencyResult;
import com.pulseguard.backend.port.IdempotencyStore;
import com.pulseguard.backend.port.RateLimitDecision;
import com.pulseguard.backend.port.RateLimiter;
import com.pulseguard.backend.security.AuthContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IngestEventServiceTest {

    private final UUID tenant = UUID.randomUUID();
    private final AuthContext auth = new AuthContext(tenant, UUID.randomUUID(), 100);
    private final UUID endpointA = UUID.randomUUID();
    private final UUID endpointB = UUID.randomUUID();

    private RateLimiter rateLimiter;
    private IdempotencyStore idempotency;
    private EndpointMatcher endpoints;
    private EventPublisher publisher;
    private IngestEventService service;
    private EventRequest request;

    @BeforeEach
    void setUp() throws Exception {
        rateLimiter = mock(RateLimiter.class);
        idempotency = mock(IdempotencyStore.class);
        endpoints = mock(EndpointMatcher.class);
        publisher = mock(EventPublisher.class);
        service = new IngestEventService(rateLimiter, idempotency, endpoints, publisher);

        request = new EventRequest("payment.succeeded", JsonMapper.builder().build().readTree("{\"amount\":100}"));

        when(rateLimiter.tryAcquire(eq(tenant), eq(100), any())).thenReturn(new RateLimitDecision(true, 99, Duration.ZERO));
        when(endpoints.matching(tenant, "payment.succeeded")).thenReturn(List.of(endpointA, endpointB));
        when(publisher.publish(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(idempotency.begin(eq(tenant), any())).thenReturn(new IdempotencyResult.Fresh());
    }

    @Test
    void freshEventGoesToEveryMatchingEndpointAndTheKeyIsCompleted() {
        IngestResult result = service.ingest(auth, request, "key-1");

        ArgumentCaptor<DeliveryMessage> sent = ArgumentCaptor.forClass(DeliveryMessage.class);
        verify(publisher, times(2)).publish(sent.capture());
        assertThat(sent.getAllValues()).extracting(DeliveryMessage::endpointId).containsExactlyInAnyOrder(endpointA, endpointB);
        assertThat(sent.getAllValues()).allSatisfy(m -> {
            assertThat(m.eventId()).isEqualTo(result.event().eventId());
            assertThat(m.tenantId()).isEqualTo(tenant);
            assertThat(m.payloadJson()).isEqualTo("{\"amount\":100}");
        });
        verify(idempotency).complete(tenant, "key-1", result.event().eventId());
        assertThat(result.event().duplicate()).isFalse();
        assertThat(result.rateLimitRemaining()).isEqualTo(99);
    }

    @Test
    void duplicateKeyReturnsTheOriginalEventAndPublishesNothing() {
        UUID original = UUID.randomUUID();
        when(idempotency.begin(tenant, "key-1")).thenReturn(new IdempotencyResult.Duplicate(original));

        IngestResult result = service.ingest(auth, request, "key-1");

        assertThat(result.event().eventId()).isEqualTo(original);
        assertThat(result.event().duplicate()).isTrue();
        verifyNoInteractions(publisher, endpoints);
        verify(idempotency, never()).complete(any(), any(), any());
    }

    @Test
    void keyStillInProgressIsAConflict() {
        when(idempotency.begin(tenant, "key-1")).thenReturn(new IdempotencyResult.InProgress());

        assertThatThrownBy(() -> service.ingest(auth, request, "key-1")).isInstanceOf(ConflictException.class);

        verifyNoInteractions(publisher);
    }

    @Test
    void overTheRateLimitNothingElseHappens() {
        when(rateLimiter.tryAcquire(eq(tenant), anyInt(), any()))
                .thenReturn(new RateLimitDecision(false, 0, Duration.ofSeconds(7)));

        assertThatThrownBy(() -> service.ingest(auth, request, "key-1"))
                .isInstanceOf(RateLimitedException.class)
                .satisfies(e -> assertThat(((RateLimitedException) e).retryAfter()).isEqualTo(Duration.ofSeconds(7)));

        verifyNoInteractions(idempotency, endpoints, publisher);
    }

    @Test
    void withoutAnIdempotencyKeyTheDuplicateCheckIsSkipped() {
        service.ingest(auth, request, null);
        service.ingest(auth, request, "   ");

        verifyNoInteractions(idempotency);
        verify(publisher, times(4)).publish(any());
    }

    @Test
    void whenKafkaFailsTheKeyIsReleasedAndTheAnswerIsUnavailable() {
        when(publisher.publish(any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        assertThatThrownBy(() -> service.ingest(auth, request, "key-1")).isInstanceOf(ServiceUnavailableException.class);

        verify(idempotency).abandon(tenant, "key-1");
        verify(idempotency, never()).complete(any(), any(), any());
    }

    @Test
    void whenOnlyOneOfTheMessagesFailsTheWholeRequestFails() {
        when(publisher.publish(any()))
                .thenReturn(CompletableFuture.completedFuture(null))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        assertThatThrownBy(() -> service.ingest(auth, request, "key-1")).isInstanceOf(ServiceUnavailableException.class);

        verify(idempotency).abandon(tenant, "key-1");
    }

    @Test
    void aFailureWhileLookingUpEndpointsAlsoReleasesTheKey() {
        when(endpoints.matching(tenant, "payment.succeeded")).thenThrow(new IllegalStateException("database down"));

        assertThatThrownBy(() -> service.ingest(auth, request, "key-1")).isInstanceOf(IllegalStateException.class);

        verify(idempotency).abandon(tenant, "key-1");
    }

    @Test
    void eventWithNoMatchingEndpointIsAcceptedWithoutPublishing() {
        when(endpoints.matching(tenant, "payment.succeeded")).thenReturn(List.of());

        IngestResult result = service.ingest(auth, request, "key-1");

        verifyNoInteractions(publisher);
        verify(idempotency).complete(tenant, "key-1", result.event().eventId());
    }

    @Test
    void ifRedisIsDownForTheDuplicateCheckTheAnswerIsUnavailableAndNothingIsPublished() {
        when(idempotency.begin(tenant, "key-1")).thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> service.ingest(auth, request, "key-1")).isInstanceOf(ServiceUnavailableException.class);

        verifyNoInteractions(publisher);
    }

    @Test
    void ifMarkingTheKeyDoneFailsTheClientStillGetsItsAcceptedEvent() {
        org.mockito.Mockito.doThrow(new IllegalStateException("redis down"))
                .when(idempotency).complete(any(), any(), any());

        IngestResult result = service.ingest(auth, request, "key-1");

        assertThat(result.event().duplicate()).isFalse();
        verify(publisher, times(2)).publish(any());
        verify(idempotency, never()).abandon(any(), any());
    }

    @Test
    void keyLongerThan255CharactersIsRejectedBeforeAnyBudgetIsUsed() {
        assertThatThrownBy(() -> service.ingest(auth, request, "k".repeat(256))).isInstanceOf(BadRequestException.class);

        verifyNoInteractions(rateLimiter, idempotency, publisher);
    }
}
