package com.pulseguard.backend.delivery;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.port.BreakerPermit;
import com.pulseguard.backend.port.BreakerStore;
import com.pulseguard.backend.port.EventPublisher;
import com.pulseguard.backend.port.RetryPublisher;
import com.pulseguard.backend.repository.DeliveryRepository;
import com.pulseguard.backend.repository.EndpointRepository;
import com.pulseguard.backend.repository.ReplayRepository;
import com.pulseguard.backend.repository.StoredDelivery;
import com.pulseguard.backend.service.AlertService;
import com.pulseguard.backend.service.ReplayService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The chaos scenario of week 4 without Kafka, a database or a network: the receiver is down, every retry fails,
 * the delivery ends in the dead-letter topic, the receiver comes back, the delivery is replayed, and it arrives.
 * Messages that the dispatcher publishes are fed back in by hand, which is what the retry loop does in production.
 */
class ReplayFlowTest {

    private static final Instant START = Instant.parse("2026-12-10T10:00:00Z");

    private final EndpointRepository endpoints = mock(EndpointRepository.class);
    private final DeliveryRepository deliveries = mock(DeliveryRepository.class);
    private final RetryPublisher topics = mock(RetryPublisher.class);
    private final EventPublisher mainTopic = mock(EventPublisher.class);
    private final BreakerStore breaker = mock(BreakerStore.class);
    private final AlertService alerts = mock(AlertService.class);
    private final ReplayRepository replayRepository = mock(ReplayRepository.class);
    private final AtomicBoolean receiverUp = new AtomicBoolean(false);

    private final List<DeliveryMessage> retryQueue = new ArrayList<>();
    private final List<DeliveryMessage> deadLetters = new ArrayList<>();
    private final List<DeliveryMessage> replayQueue = new ArrayList<>();

    private DeliveryDispatcher dispatcher;
    private Endpoint endpoint;

    @BeforeEach
    void setUp() {
        endpoint = new Endpoint();
        endpoint.setId(UUID.randomUUID());
        endpoint.setTenantId(UUID.randomUUID());
        endpoint.setMaxConcurrency(5);
        endpoint.setState(EndpointState.ACTIVE);
        when(endpoints.findById(endpoint.getId())).thenReturn(Optional.of(endpoint));
        when(endpoints.findByIdAndTenantId(endpoint.getId(), endpoint.getTenantId())).thenReturn(Optional.of(endpoint));
        when(breaker.tryAcquire(any())).thenReturn(BreakerPermit.ALLOW);
        when(topics.publishTo(any(), any())).thenAnswer(call -> {
            String topic = call.getArgument(0);
            DeliveryMessage message = call.getArgument(1);
            (topic.equals(KafkaTopicConfig.DLQ) ? deadLetters : retryQueue).add(message);
            return CompletableFuture.completedFuture(null);
        });
        when(mainTopic.publish(any())).thenAnswer(call -> {
            replayQueue.add(call.getArgument(0));
            return CompletableFuture.completedFuture(null);
        });

        WebhookSenderStub sender = new WebhookSenderStub();
        RetryPolicy policy = new ExponentialTierPolicy(Clock.fixed(START, ZoneOffset.UTC), 5, () -> 0.5);
        dispatcher = new DeliveryDispatcher(endpoints, sender, deliveries, policy, topics, breaker, alerts, 100);
    }

    @AfterEach
    void tearDown() {
        dispatcher.shutdown();
    }

    /** Answers 200 while the receiver is up and 503 while it is down. */
    private class WebhookSenderStub implements com.pulseguard.backend.port.WebhookSender {
        @Override
        public DeliveryOutcome send(DeliveryMessage message, Endpoint endpoint, java.util.Map<String, String> extraHeaders) {
            return receiverUp.get()
                    ? new DeliveryOutcome.Success(200, 3)
                    : new DeliveryOutcome.Retryable(503, "HTTP 503", null);
        }
    }

    private DeliveryMessage runUntilDeadLettered() {
        DeliveryMessage first = DeliveryMessage.firstAttempt(UUID.randomUUID(), endpoint.getId(), endpoint.getTenantId(),
                "payment.succeeded", "{\"amount\": 100}", START);
        dispatcher.dispatch(first).join();
        while (deadLetters.isEmpty()) {
            DeliveryMessage next = retryQueue.remove(0);       // what the retry loop would read, after notBefore
            dispatcher.dispatch(next).join();
        }
        return first;
    }

    @Test
    void killTheReceiverAndTheDeliveryRetriesThenLandsInTheDeadLetterTopic() {
        DeliveryMessage first = runUntilDeadLettered();

        assertThat(deadLetters).hasSize(1);
        assertThat(deadLetters.get(0).deliveryId()).isEqualTo(first.deliveryId());
        assertThat(deadLetters.get(0).attempt()).isEqualTo(5);                   // five tries, then it gave up
        assertThat(retryQueue).isEmpty();
        verify(alerts).deliveryDeadLettered(eq(endpoint.getTenantId()), eq(endpoint.getId()), eq(first.deliveryId()), any());
    }

    @Test
    void afterTheReceiverComesBackAReplayDeliversTheSameEventFromTheFirstAttempt() {
        DeliveryMessage first = runUntilDeadLettered();
        StoredDelivery stored = new StoredDelivery(first.deliveryId(), first.eventId(), first.endpointId(), first.tenantId(),
                first.eventType(), first.payloadJson(), DeliveryStatus.DLQ, first.createdAt(), null);
        when(replayRepository.findOwned(first.tenantId(), first.deliveryId())).thenReturn(Optional.of(stored));
        ReplayService replayService = new ReplayService(replayRepository, endpoints, mainTopic, Clock.fixed(START.plusSeconds(7200), ZoneOffset.UTC));

        receiverUp.set(true);                                                    // the receiver was fixed
        ReplayService.Replayed replayed = replayService.replay(first.tenantId(), "api-key-1", first.deliveryId(), null);

        assertThat(replayQueue).hasSize(1);
        DeliveryMessage again = replayQueue.get(0);
        assertThat(again.attempt()).isEqualTo(1);
        assertThat(again.deliveryId()).isEqualTo(replayed.deliveryId()).isNotEqualTo(first.deliveryId());
        assertThat(again.eventId()).isEqualTo(first.eventId());
        assertThat(again.payloadJson()).isEqualTo(first.payloadJson());

        dispatcher.dispatch(again).join();

        ArgumentCaptor<DeliveryOutcome> recorded = ArgumentCaptor.forClass(DeliveryOutcome.class);
        verify(deliveries, atLeastOnce()).record(eq(again), recorded.capture());
        assertThat(recorded.getValue()).isInstanceOf(DeliveryOutcome.Success.class);
        assertThat(deadLetters).hasSize(1);                                      // the replay did not fail again
    }

    @Test
    void replayingWhileTheReceiverIsStillDownFailsAgainAndIsRetriedLikeANewDelivery() {
        DeliveryMessage first = runUntilDeadLettered();
        StoredDelivery stored = new StoredDelivery(first.deliveryId(), first.eventId(), first.endpointId(), first.tenantId(),
                first.eventType(), first.payloadJson(), DeliveryStatus.DLQ, first.createdAt(), null);
        when(replayRepository.findOwned(first.tenantId(), first.deliveryId())).thenReturn(Optional.of(stored));
        ReplayService replayService = new ReplayService(replayRepository, endpoints, mainTopic, Clock.fixed(START.plusSeconds(7200), ZoneOffset.UTC));

        replayService.replay(first.tenantId(), "api-key-1", first.deliveryId(), null);
        dispatcher.dispatch(replayQueue.get(0)).join();

        assertThat(retryQueue).hasSize(1);                                       // back on the retry ladder, from tier one
        assertThat(retryQueue.get(0).attempt()).isEqualTo(2);
    }
}
