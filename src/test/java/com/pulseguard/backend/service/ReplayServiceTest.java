package com.pulseguard.backend.service;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryStatus;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.exception.ConflictException;
import com.pulseguard.backend.exception.NotFoundException;
import com.pulseguard.backend.exception.ServiceUnavailableException;
import com.pulseguard.backend.port.EventPublisher;
import com.pulseguard.backend.repository.EndpointRepository;
import com.pulseguard.backend.repository.ReplayRepository;
import com.pulseguard.backend.repository.StoredDelivery;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ReplayServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-10T10:00:00.123456789Z");

    private final ReplayRepository replays = mock(ReplayRepository.class);
    private final EndpointRepository endpoints = mock(EndpointRepository.class);
    private final EventPublisher publisher = mock(EventPublisher.class);
    private final ReplayService service = new ReplayService(replays, endpoints, publisher, Clock.fixed(NOW, ZoneOffset.UTC));

    private final UUID tenant = UUID.randomUUID();
    private final UUID endpointId = UUID.randomUUID();
    private final String requestedBy = UUID.randomUUID().toString();

    private StoredDelivery failed(DeliveryStatus status) {
        return new StoredDelivery(UUID.randomUUID(), UUID.randomUUID(), endpointId, tenant, "payment.succeeded",
                "{\"amount\": 100,  \"note\":\"keep   my spaces\"}", status, Instant.parse("2026-12-09T08:00:00Z"), null);
    }

    private void endpointIs(EndpointState state) {
        Endpoint endpoint = new Endpoint();
        endpoint.setId(endpointId);
        endpoint.setTenantId(tenant);
        endpoint.setState(state);
        when(endpoints.findByIdAndTenantId(endpointId, tenant)).thenReturn(Optional.of(endpoint));
    }

    private void owned(StoredDelivery delivery) {
        when(replays.findOwned(tenant, delivery.id())).thenReturn(Optional.of(delivery));
    }

    private void brokerWorks() {
        when(publisher.publish(any())).thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    void aFailedDeliveryIsSavedAsANewDeliveryAndThenQueuedFromTheFirstAttempt() {
        StoredDelivery original = failed(DeliveryStatus.DLQ);
        owned(original);
        endpointIs(EndpointState.ACTIVE);
        brokerWorks();

        ReplayService.Replayed result = service.replay(tenant, requestedBy, original.id(), null);

        ArgumentCaptor<UUID> newId = ArgumentCaptor.forClass(UUID.class);
        ArgumentCaptor<Instant> createdAt = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<DeliveryMessage> queued = ArgumentCaptor.forClass(DeliveryMessage.class);
        InOrder order = inOrder(replays, publisher);
        order.verify(replays).insertReplay(eq(original), newId.capture(), createdAt.capture(), any(), eq(requestedBy), eq(null), eq(null));
        order.verify(publisher).publish(queued.capture());

        DeliveryMessage message = queued.getValue();
        assertThat(message.attempt()).isEqualTo(1);
        assertThat(message.deliveryId()).isEqualTo(newId.getValue()).isNotEqualTo(original.id());
        assertThat(message.eventId()).isEqualTo(original.eventId());
        assertThat(message.endpointId()).isEqualTo(endpointId);
        assertThat(message.tenantId()).isEqualTo(tenant);
        assertThat(message.payloadJson()).isEqualTo(original.payload());       // byte for byte, so the signature is over the same text
        assertThat(message.createdAt()).isEqualTo(createdAt.getValue());        // the worker's write must find the PENDING row
        assertThat(createdAt.getValue().getNano() % 1000).isZero();             // Postgres keeps microseconds only
        assertThat(result).isEqualTo(new ReplayService.Replayed(original.id(), newId.getValue()));
    }

    @Test
    void aDeliveryOfAnotherTenantLooksLikeItDoesNotExist() {
        UUID someoneElsesDelivery = UUID.randomUUID();
        when(replays.findOwned(tenant, someoneElsesDelivery)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.replay(tenant, requestedBy, someoneElsesDelivery, null))
                .isInstanceOf(NotFoundException.class);

        verify(replays, never()).insertReplay(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(publisher);
    }

    @Test
    void onlyDeliveriesThatFailedForGoodCanBeReplayed() {
        for (DeliveryStatus status : List.of(DeliveryStatus.PENDING, DeliveryStatus.RETRYING, DeliveryStatus.DELIVERED)) {
            StoredDelivery delivery = failed(status);
            owned(delivery);
            endpointIs(EndpointState.ACTIVE);

            assertThatThrownBy(() -> service.replay(tenant, requestedBy, delivery.id(), null))
                    .as(status.name()).isInstanceOf(ConflictException.class);
        }
        verifyNoInteractions(publisher);
    }

    @Test
    void aDeletedEndpointCannotBeReplayedTo() {
        StoredDelivery original = failed(DeliveryStatus.DLQ);
        owned(original);
        when(endpoints.findByIdAndTenantId(endpointId, tenant)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.replay(tenant, requestedBy, original.id(), null))
                .isInstanceOf(ConflictException.class).hasMessageContaining("no longer exists");
    }

    @Test
    void aDisabledEndpointCannotBeReplayedToButAPausedOneCan() {
        StoredDelivery original = failed(DeliveryStatus.DLQ);
        owned(original);
        brokerWorks();

        endpointIs(EndpointState.DISABLED);
        assertThatThrownBy(() -> service.replay(tenant, requestedBy, original.id(), null))
                .isInstanceOf(ConflictException.class).hasMessageContaining("disabled");

        endpointIs(EndpointState.PAUSED_BY_BREAKER);
        assertThat(service.replay(tenant, requestedBy, original.id(), null).replayOf()).isEqualTo(original.id());
    }

    @Test
    void ifTheMessageCannotBeQueuedTheNewDeliveryIsTakenBackAndTheClientCanRetry() {
        StoredDelivery original = failed(DeliveryStatus.DLQ);
        owned(original);
        endpointIs(EndpointState.ACTIVE);
        when(publisher.publish(any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        assertThatThrownBy(() -> service.replay(tenant, requestedBy, original.id(), null))
                .isInstanceOf(ServiceUnavailableException.class);

        ArgumentCaptor<UUID> newId = ArgumentCaptor.forClass(UUID.class);
        verify(replays).insertReplay(eq(original), newId.capture(), any(), any(), any(), any(), any());
        verify(replays).undoReplay(eq(original), eq(newId.getValue()), any(), any());   // no PENDING delivery with nothing behind it
    }

    // ------------------------------------------------------------ idempotency key

    @Test
    void repeatingARequestWithTheSameKeyReturnsTheFirstResultAndSendsNothing() {
        StoredDelivery original = failed(DeliveryStatus.DLQ);
        UUID firstReplay = UUID.randomUUID();
        when(replays.findByIdempotencyKey(tenant, "key-1"))
                .thenReturn(Optional.of(new ReplayRepository.DoneReplay(original.id(), firstReplay)));

        ReplayService.Replayed result = service.replay(tenant, requestedBy, original.id(), "key-1");

        assertThat(result).isEqualTo(new ReplayService.Replayed(original.id(), firstReplay));
        verifyNoInteractions(publisher);
        verify(replays, never()).insertReplay(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aKeyReusedForAnotherDeliveryIsRefused() {
        when(replays.findByIdempotencyKey(tenant, "key-1"))
                .thenReturn(Optional.of(new ReplayRepository.DoneReplay(UUID.randomUUID(), UUID.randomUUID())));

        assertThatThrownBy(() -> service.replay(tenant, requestedBy, UUID.randomUUID(), "key-1"))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void twoRequestsWithTheSameKeyAtTheSameTimeSendOnlyOne() {
        StoredDelivery original = failed(DeliveryStatus.DLQ);
        UUID winner = UUID.randomUUID();
        owned(original);
        endpointIs(EndpointState.ACTIVE);
        when(replays.findByIdempotencyKey(tenant, "key-1"))
                .thenReturn(Optional.empty())                                                       // first look: nothing yet
                .thenReturn(Optional.of(new ReplayRepository.DoneReplay(original.id(), winner)));  // after losing the race
        org.mockito.Mockito.doThrow(new DuplicateKeyException("uq_replay_audit_idempotency"))
                .when(replays).insertReplay(any(), any(), any(), any(), any(), eq("key-1"), any());

        ReplayService.Replayed result = service.replay(tenant, requestedBy, original.id(), "key-1");

        assertThat(result.deliveryId()).isEqualTo(winner);
        verifyNoInteractions(publisher);
    }

    // ------------------------------------------------------------ bulk

    private List<StoredDelivery> failedList(int count) {
        List<StoredDelivery> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(failed(DeliveryStatus.DLQ));
        }
        return list;
    }

    @Test
    void bulkReplaysEveryFailedDeliveryOfTheEndpointAndGroupsThemUnderOneBulkId() {
        endpointIs(EndpointState.ACTIVE);
        brokerWorks();
        when(replays.findReplayable(tenant, endpointId, 500)).thenReturn(failedList(3));

        ReplayService.BulkResult result = service.replayAll(tenant, requestedBy, endpointId, 500);

        assertThat(result.replayed()).isEqualTo(3);
        assertThat(result.failed()).isZero();
        assertThat(result.more()).isFalse();
        ArgumentCaptor<UUID> bulkIds = ArgumentCaptor.forClass(UUID.class);
        verify(replays, org.mockito.Mockito.times(3)).insertReplay(any(), any(), any(), any(), eq(requestedBy), eq(null), bulkIds.capture());
        assertThat(bulkIds.getAllValues()).containsOnly(result.bulkId());
    }

    @Test
    void bulkSaysThereIsMoreWhenTheLimitWasReached() {
        endpointIs(EndpointState.ACTIVE);
        brokerWorks();
        when(replays.findReplayable(tenant, endpointId, 2)).thenReturn(failedList(2));

        assertThat(service.replayAll(tenant, requestedBy, endpointId, 2).more()).isTrue();
    }

    @Test
    void bulkLimitIsKeptBetweenOneAndTheMaximum() {
        endpointIs(EndpointState.ACTIVE);
        when(replays.findReplayable(eq(tenant), eq(endpointId), anyInt())).thenReturn(List.of());

        service.replayAll(tenant, requestedBy, endpointId, 100_000);
        service.replayAll(tenant, requestedBy, endpointId, 0);

        verify(replays).findReplayable(tenant, endpointId, ReplayService.MAX_BULK);
        verify(replays).findReplayable(tenant, endpointId, 1);
    }

    @Test
    void bulkStopsAtTheFirstQueueFailureAndCountsTheRestAsFailed() {
        endpointIs(EndpointState.ACTIVE);
        when(publisher.publish(any()))
                .thenReturn(CompletableFuture.completedFuture(null))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));
        when(replays.findReplayable(tenant, endpointId, 500)).thenReturn(failedList(5));

        ReplayService.BulkResult result = service.replayAll(tenant, requestedBy, endpointId, 500);

        assertThat(result.replayed()).isEqualTo(1);
        assertThat(result.failed()).isEqualTo(4);            // the one that failed and the three never tried
        verify(replays, org.mockito.Mockito.times(2)).insertReplay(any(), any(), any(), any(), any(), any(), any());
        verify(replays).undoReplay(any(), any(), any(), any());
    }

    @Test
    void bulkOfAnotherTenantsEndpointIsRefused() {
        when(endpoints.findByIdAndTenantId(endpointId, tenant)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.replayAll(tenant, requestedBy, endpointId, 500))
                .isInstanceOf(ConflictException.class);

        verify(replays, never()).findReplayable(any(), any(), anyInt());
    }
}
