package com.pulseguard.backend.delivery;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.port.BreakerPermit;
import com.pulseguard.backend.port.BreakerState;
import com.pulseguard.backend.port.BreakerStore;
import com.pulseguard.backend.port.RetryPublisher;
import com.pulseguard.backend.service.AlertService;
import com.pulseguard.backend.port.WebhookSender;
import com.pulseguard.backend.repository.DeliveryRepository;
import com.pulseguard.backend.repository.EndpointRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DeliveryDispatcherTest {

    private final Map<UUID, Endpoint> endpointsById = new ConcurrentHashMap<>();
    private final EndpointRepository endpoints = mock(EndpointRepository.class);
    private final DeliveryRepository deliveries = mock(DeliveryRepository.class);
    private final List<DeliveryDispatcher> created = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(breaker.tryAcquire(any())).thenReturn(BreakerPermit.ALLOW);
        when(retryPublisher.publishTo(any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(endpoints.findById(any())).thenAnswer(call -> Optional.ofNullable(endpointsById.get(call.<UUID>getArgument(0))));
    }

    @AfterEach
    void tearDown() {
        created.forEach(DeliveryDispatcher::shutdown);
    }

    private final RetryPolicy retryPolicy = mock(RetryPolicy.class);
    private final RetryPublisher retryPublisher = mock(RetryPublisher.class);
    private final BreakerStore breaker = mock(BreakerStore.class);
    private final AlertService alerts = mock(AlertService.class);

    private DeliveryDispatcher dispatcher(WebhookSender sender, int maxInFlight) {
        DeliveryDispatcher dispatcher = new DeliveryDispatcher(endpoints, sender, deliveries, retryPolicy, retryPublisher, breaker, alerts, maxInFlight);
        created.add(dispatcher);
        return dispatcher;
    }

    private Endpoint endpoint(int maxConcurrency, EndpointState state) {
        Endpoint endpoint = new Endpoint();
        endpoint.setId(UUID.randomUUID());
        endpoint.setMaxConcurrency(maxConcurrency);
        endpoint.setState(state);
        endpointsById.put(endpoint.getId(), endpoint);
        return endpoint;
    }

    private DeliveryMessage messageFor(Endpoint endpoint) {
        return DeliveryMessage.firstAttempt(UUID.randomUUID(), endpoint.getId(), UUID.randomUUID(),
                "payment.succeeded", "{}", Instant.now());
    }

    /** Counts how many sends run at the same time, and can hold sends until released. */
    private static class BlockingSender implements WebhookSender {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger maxRunning = new AtomicInteger();
        final UUID blockedEndpoint;   // null = block every endpoint

        BlockingSender(UUID blockedEndpoint) {
            this.blockedEndpoint = blockedEndpoint;
        }

        @Override
        public DeliveryOutcome send(DeliveryMessage message, com.pulseguard.backend.entity.Endpoint endpoint,
                                    Map<String, String> extraHeaders) {
            int now = running.incrementAndGet();
            maxRunning.accumulateAndGet(now, Math::max);
            try {
                if (blockedEndpoint == null || blockedEndpoint.equals(message.endpointId())) {
                    release.await(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                running.decrementAndGet();
            }
            return new DeliveryOutcome.Success(200, 1);
        }
    }

    @Test
    void successfulSendIsRecorded() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryMessage message = messageFor(endpoint);
        DeliveryOutcome outcome = new DeliveryOutcome.Success(200, 3);
        DeliveryDispatcher dispatcher = dispatcher((m, e, h) -> outcome, 100);

        dispatcher.dispatch(message).join();

        verify(deliveries).record(message, outcome);
    }

    @Test
    void retryableFailureIsRecordedAndQueuedOnTheChosenTopicWithTheNextAttempt() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryMessage message = messageFor(endpoint);
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(503, "http 503", null);
        Instant notBefore = Instant.parse("2026-12-06T10:00:05Z");
        when(retryPolicy.next(1, failure)).thenReturn(Optional.of(new RetryDecision("webhook-retry-5s", notBefore)));
        when(retryPublisher.publishTo(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        dispatcher((m, e, h) -> failure, 100).dispatch(message).join();

        verify(deliveries).record(message, failure);
        verify(retryPublisher).publishTo("webhook-retry-5s", message.nextAttempt(notBefore));
        assertThat(message.nextAttempt(notBefore).attempt()).isEqualTo(2);
        assertThat(message.nextAttempt(notBefore).deliveryId()).isEqualTo(message.deliveryId());
    }

    @Test
    void exhaustedRetriesAreRecordedAsPermanentAndNothingIsQueued() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryMessage message = messageFor(endpoint);
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(503, "http 503", null);
        when(retryPolicy.next(1, failure)).thenReturn(Optional.empty());

        dispatcher((m, e, h) -> failure, 100).dispatch(message).join();

        verify(deliveries).record(message, new DeliveryOutcome.Permanent(503, "retries exhausted after 1 attempts: http 503"));
        verify(retryPublisher).publishTo(KafkaTopicConfig.DLQ, message);   // the original message, for a later replay
        verify(retryPublisher, never()).publishTo(eq("webhook-retry-5s"), any());
    }

    @Test
    void failureWithoutAHttpReplyIsRecordedWithStatusZeroWhenExhausted() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryMessage message = messageFor(endpoint);
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(null, "timeout", null);
        when(retryPolicy.next(1, failure)).thenReturn(Optional.empty());

        dispatcher((m, e, h) -> failure, 100).dispatch(message).join();

        verify(deliveries).record(message, new DeliveryOutcome.Permanent(0, "retries exhausted after 1 attempts: timeout"));
    }

    @Test
    void rejectedByTheBreakerNothingIsSentOrRecordedAndTheSameAttemptIsParked() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryMessage message = messageFor(endpoint);
        WebhookSender sender = mock(WebhookSender.class);
        Instant parkedUntil = Instant.parse("2026-12-08T10:01:00Z");
        when(breaker.tryAcquire(endpoint.getId())).thenReturn(BreakerPermit.REJECT);
        when(retryPolicy.defer()).thenReturn(new RetryDecision("webhook-retry-1m", parkedUntil));

        dispatcher(sender, 100).dispatch(message).join();

        verifyNoInteractions(sender);
        verifyNoInteractions(deliveries);                    // no attempt happened, so no attempt row
        verify(retryPublisher).publishTo("webhook-retry-1m", message.deferred(parkedUntil));
        assertThat(message.deferred(parkedUntil).attempt()).isEqualTo(message.attempt());   // no attempt used up
        verify(breaker, never()).recordFailure(any());
        verify(breaker, never()).recordSuccess(any());
    }

    @Test
    void aRetryableFailureIsReportedToTheBreakerAsAFailure() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(503, "http 503", null);
        when(retryPolicy.next(1, failure)).thenReturn(Optional.empty());

        dispatcher((m, e, h) -> failure, 100).dispatch(messageFor(endpoint)).join();

        verify(breaker).recordFailure(endpoint.getId());
        verify(breaker, never()).recordSuccess(any());
    }

    @Test
    void whenTheBreakerOpensTheEndpointIsMarkedPausedByTheBreaker() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(503, "http 503", null);
        when(retryPolicy.next(1, failure)).thenReturn(Optional.empty());
        when(breaker.recordFailure(endpoint.getId())).thenReturn(BreakerState.OPEN);

        dispatcher((m, e, h) -> failure, 100).dispatch(messageFor(endpoint)).join();

        verify(endpoints).transition(endpoint.getId(), EndpointState.ACTIVE, EndpointState.PAUSED_BY_BREAKER);
    }

    @Test
    void aFailureThatLeavesTheBreakerClosedDoesNotTouchTheEndpointState() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(503, "http 503", null);
        when(retryPolicy.next(1, failure)).thenReturn(Optional.empty());
        when(breaker.recordFailure(endpoint.getId())).thenReturn(BreakerState.CLOSED);

        dispatcher((m, e, h) -> failure, 100).dispatch(messageFor(endpoint)).join();

        verify(endpoints, never()).transition(any(), any(), any());
    }

    @Test
    void pausingAnEndpointRaisesOneAlertForTheTenant() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        endpoint.setTenantId(UUID.randomUUID());
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(503, "http 503", null);
        when(retryPolicy.next(1, failure)).thenReturn(Optional.empty());
        when(breaker.recordFailure(endpoint.getId())).thenReturn(BreakerState.OPEN);
        when(endpoints.transition(endpoint.getId(), EndpointState.ACTIVE, EndpointState.PAUSED_BY_BREAKER)).thenReturn(1);

        dispatcher((m, e, h) -> failure, 100).dispatch(messageFor(endpoint)).join();

        verify(alerts).endpointPaused(endpoint.getTenantId(), endpoint.getId());
    }

    @Test
    void noAlertWhenAnotherWorkerAlreadyPausedTheEndpoint() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(503, "http 503", null);
        when(retryPolicy.next(1, failure)).thenReturn(Optional.empty());
        when(breaker.recordFailure(endpoint.getId())).thenReturn(BreakerState.OPEN);
        when(endpoints.transition(any(), any(), any())).thenReturn(0);      // the conditional update changed no row

        dispatcher((m, e, h) -> failure, 100).dispatch(messageFor(endpoint)).join();

        verify(alerts, never()).endpointPaused(any(), any());
    }

    @Test
    void aDeadLetteredDeliveryRaisesAnAlertWithTheReason() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryMessage message = messageFor(endpoint);

        dispatcher((m, e, h) -> new DeliveryOutcome.Permanent(404, "HTTP 404"), 100).dispatch(message).join();

        verify(alerts).deliveryDeadLettered(message.tenantId(), endpoint.getId(), message.deliveryId(), "HTTP 404");
    }

    @Test
    void aFailingAlertNeverFailsTheDelivery() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        org.mockito.Mockito.doThrow(new IllegalStateException("settings table missing"))
                .when(alerts).deliveryDeadLettered(any(), any(), any(), any());

        dispatcher((m, e, h) -> new DeliveryOutcome.Permanent(404, "HTTP 404"), 100)
                .dispatch(messageFor(endpoint)).join();          // does not throw

        verify(retryPublisher).publishTo(eq(KafkaTopicConfig.DLQ), any());
    }

    @Test
    void successRaisesNoAlert() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);

        dispatcher((m, e, h) -> new DeliveryOutcome.Success(200, 1), 100).dispatch(messageFor(endpoint)).join();

        verifyNoInteractions(alerts);
    }

    @Test
    void aSuccessfulProbeMakesAPausedEndpointActiveAgain() {
        Endpoint endpoint = endpoint(5, EndpointState.PAUSED_BY_BREAKER);
        when(breaker.tryAcquire(endpoint.getId())).thenReturn(BreakerPermit.PROBE);
        when(breaker.recordSuccess(endpoint.getId())).thenReturn(BreakerState.CLOSED);

        dispatcher((m, e, h) -> new DeliveryOutcome.Success(200, 1), 100).dispatch(messageFor(endpoint)).join();

        verify(endpoints).transition(endpoint.getId(), EndpointState.PAUSED_BY_BREAKER, EndpointState.ACTIVE);
    }

    @Test
    void aHealthyActiveEndpointCausesNoStateWrites() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        when(breaker.recordSuccess(endpoint.getId())).thenReturn(BreakerState.CLOSED);

        dispatcher((m, e, h) -> new DeliveryOutcome.Success(200, 1), 100).dispatch(messageFor(endpoint)).join();

        verify(endpoints, never()).transition(any(), any(), any());
    }

    @Test
    void ifTheStateCannotBeSavedTheDeliveryIsStillRecorded() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(503, "http 503", null);
        when(retryPolicy.next(1, failure)).thenReturn(Optional.empty());
        when(breaker.recordFailure(endpoint.getId())).thenReturn(BreakerState.OPEN);
        when(endpoints.transition(any(), any(), any())).thenThrow(new IllegalStateException("db busy"));
        DeliveryMessage message = messageFor(endpoint);

        dispatcher((m, e, h) -> failure, 100).dispatch(message).join();   // does not throw

        verify(deliveries).record(eq(message), any());
    }

    @Test
    void successAndPermanentFailureAreReportedAsReachable() {
        Endpoint ok = endpoint(5, EndpointState.ACTIVE);
        Endpoint rejecting = endpoint(5, EndpointState.ACTIVE);

        dispatcher((m, e, h) -> new DeliveryOutcome.Success(200, 1), 100).dispatch(messageFor(ok)).join();
        dispatcher((m, e, h) -> new DeliveryOutcome.Permanent(404, "http 404"), 100).dispatch(messageFor(rejecting)).join();

        verify(breaker).recordSuccess(ok.getId());
        verify(breaker).recordSuccess(rejecting.getId());    // a 404 is an answer: the endpoint is alive
        verify(breaker, never()).recordFailure(any());
    }

    @Test
    void anExceptionFromTheSenderIsReportedAsAFailureSoAProbeCannotGetStuck() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        WebhookSender broken = (m, e, h) -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> dispatcher(broken, 100).dispatch(messageFor(endpoint)).join())
                .hasRootCauseMessage("boom");

        verify(breaker).recordFailure(endpoint.getId());
    }

    @Test
    void theBreakerIsNotAskedForAnEndpointThatDoesNotExistOrIsDisabled() {
        Endpoint disabled = endpoint(5, EndpointState.DISABLED);
        WebhookSender sender = mock(WebhookSender.class);

        dispatcher(sender, 100).dispatch(messageFor(disabled)).join();

        verifyNoInteractions(breaker);
    }

    @Test
    void permanentFailureIsSavedThenSentToTheDeadLetterTopic() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryMessage message = messageFor(endpoint);
        DeliveryOutcome.Permanent failure = new DeliveryOutcome.Permanent(404, "http 404");

        dispatcher((m, e, h) -> failure, 100).dispatch(message).join();

        InOrder order = inOrder(deliveries, retryPublisher);
        order.verify(deliveries).record(message, failure);
        order.verify(retryPublisher).publishTo(KafkaTopicConfig.DLQ, message);
        verifyNoInteractions(retryPolicy);
    }

    @Test
    void successIsNeverSentToAnyTopic() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);

        dispatcher((m, e, h) -> new DeliveryOutcome.Success(200, 1), 100).dispatch(messageFor(endpoint)).join();

        verifyNoInteractions(retryPublisher);
    }

    @Test
    void ifTheDeadLetterCannotBeSavedTheDispatchFailsSoTheMessageIsNotLost() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        when(retryPublisher.publishTo(any(), any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        assertThatThrownBy(() -> dispatcher((m, e, h) -> new DeliveryOutcome.Permanent(404, "http 404"), 100)
                .dispatch(messageFor(endpoint)).join())
                .hasRootCauseMessage("broker down");
    }

    @Test
    void ifTheRetryCannotBeQueuedTheDispatchFailsSoTheMessageIsNotLost() {
        Endpoint endpoint = endpoint(5, EndpointState.ACTIVE);
        DeliveryMessage message = messageFor(endpoint);
        DeliveryOutcome.Retryable failure = new DeliveryOutcome.Retryable(503, "http 503", null);
        when(retryPolicy.next(1, failure)).thenReturn(Optional.of(new RetryDecision("webhook-retry-5s", Instant.now())));
        when(retryPublisher.publishTo(any(), any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        assertThatThrownBy(() -> dispatcher((m, e, h) -> failure, 100).dispatch(message).join())
                .hasRootCauseMessage("broker down");
    }

    @Test
    void unknownEndpointIsRecordedAsPermanentWithoutSending() {
        DeliveryMessage message = DeliveryMessage.firstAttempt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "payment.succeeded", "{}", Instant.now());
        WebhookSender sender = mock(WebhookSender.class);

        dispatcher(sender, 100).dispatch(message).join();

        verifyNoInteractions(sender);
        verify(deliveries).record(message, new DeliveryOutcome.Permanent(0, "endpoint not found"));
        verify(retryPublisher).publishTo(KafkaTopicConfig.DLQ, message);
    }

    @Test
    void disabledEndpointIsNotCalled() {
        Endpoint endpoint = endpoint(5, EndpointState.DISABLED);
        DeliveryMessage message = messageFor(endpoint);
        WebhookSender sender = mock(WebhookSender.class);

        dispatcher(sender, 100).dispatch(message).join();

        verifyNoInteractions(sender);
        verify(deliveries).record(message, new DeliveryOutcome.Permanent(0, "endpoint disabled"));
        verify(retryPublisher).publishTo(KafkaTopicConfig.DLQ, message);
    }

    @Test
    void oneSlowEndpointDoesNotBlockHealthyOnes() throws Exception {
        Endpoint slow = endpoint(2, EndpointState.ACTIVE);
        Endpoint healthy = endpoint(20, EndpointState.ACTIVE);
        BlockingSender sender = new BlockingSender(slow.getId());
        DeliveryDispatcher dispatcher = dispatcher(sender, 100);

        List<CompletableFuture<Void>> slowOnes = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            slowOnes.add(dispatcher.dispatch(messageFor(slow)));    // 6 messages, but only 2 may run at once
        }
        List<CompletableFuture<Void>> healthyOnes = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            healthyOnes.add(dispatcher.dispatch(messageFor(healthy)));
        }

        // The healthy endpoint finishes while the slow one is still stuck.
        CompletableFuture.allOf(healthyOnes.toArray(CompletableFuture[]::new)).get(3, TimeUnit.SECONDS);
        assertThat(slowOnes).noneMatch(CompletableFuture::isDone);

        sender.release.countDown();
        CompletableFuture.allOf(slowOnes.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
    }

    @Test
    void perEndpointLimitIsRespected() throws Exception {
        Endpoint endpoint = endpoint(3, EndpointState.ACTIVE);
        BlockingSender sender = new BlockingSender(null);
        DeliveryDispatcher dispatcher = dispatcher(sender, 100);

        List<CompletableFuture<Void>> all = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            all.add(dispatcher.dispatch(messageFor(endpoint)));
        }
        Thread.sleep(300);   // let every virtual thread that can start, start
        sender.release.countDown();
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);

        assertThat(sender.maxRunning.get()).isEqualTo(3);
    }

    @Test
    void globalLimitIsRespectedAcrossEndpoints() throws Exception {
        BlockingSender sender = new BlockingSender(null);
        DeliveryDispatcher dispatcher = dispatcher(sender, 4);

        List<CompletableFuture<Void>> all = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            all.add(dispatcher.dispatch(messageFor(endpoint(20, EndpointState.ACTIVE))));   // 15 different endpoints
        }
        Thread.sleep(300);
        sender.release.countDown();
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);

        assertThat(sender.maxRunning.get()).isEqualTo(4);
    }

    @Test
    void permitsAreReleasedWhenTheSenderThrows() {
        Endpoint endpoint = endpoint(1, EndpointState.ACTIVE);
        AtomicInteger calls = new AtomicInteger();
        // Global and per-endpoint limit are both 1: if a permit leaked, the second call would wait forever.
        DeliveryDispatcher dispatcher = dispatcher((m, e, h) -> {
            if (calls.getAndIncrement() == 0) {
                throw new IllegalStateException("boom");
            }
            return new DeliveryOutcome.Success(200, 1);
        }, 1);

        CompletableFuture<Void> first = dispatcher.dispatch(messageFor(endpoint));
        assertThatThrownBy(() -> first.get(3, TimeUnit.SECONDS)).hasRootCauseInstanceOf(IllegalStateException.class);

        CompletableFuture<Void> second = dispatcher.dispatch(messageFor(endpoint));
        assertThat(second).succeedsWithin(3, TimeUnit.SECONDS);
    }

    @Test
    void changedMaxConcurrencyTakesEffectForNewMessages() throws Exception {
        Endpoint endpoint = endpoint(1, EndpointState.ACTIVE);
        BlockingSender sender = new BlockingSender(null);
        DeliveryDispatcher dispatcher = dispatcher(sender, 100);

        dispatcher.dispatch(messageFor(endpoint));          // takes the only permit of the old limit and waits
        Thread.sleep(200);
        endpoint.setMaxConcurrency(3);                      // the owner raised the limit
        List<CompletableFuture<Void>> more = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            more.add(dispatcher.dispatch(messageFor(endpoint)));
        }
        Thread.sleep(300);

        assertThat(sender.running.get()).isEqualTo(3);      // the 2 new ones did not wait behind the old permit
        sender.release.countDown();
        CompletableFuture.allOf(more.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
    }
}
