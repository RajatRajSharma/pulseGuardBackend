package com.pulseguard.backend.delivery;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.port.BreakerPermit;
import com.pulseguard.backend.port.BreakerStore;
import com.pulseguard.backend.port.RetryPublisher;
import com.pulseguard.backend.service.AlertService;
import com.pulseguard.backend.port.WebhookSender;
import com.pulseguard.backend.repository.DeliveryRepository;
import com.pulseguard.backend.repository.EndpointRepository;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The worked example of LLD section 14, with the real policy and the real dispatcher, and no Kafka:
 * a message is delivered, and whatever the dispatcher publishes is fed back in as the next message,
 * which is what the retry topics and the retry poll loop do in production.
 */
class RetryFlowTest {

    private static final Instant START = Instant.parse("2026-12-07T10:00:00Z");

    private final EndpointRepository endpoints = mock(EndpointRepository.class);
    private final DeliveryRepository deliveries = mock(DeliveryRepository.class);
    private final RetryPublisher publisher = mock(RetryPublisher.class);
    /** Every (topic, message) the dispatcher published, in order. */
    private final List<Published> published = new ArrayList<>();
    private final List<DeliveryOutcome> outcomes = new ArrayList<>();
    private DeliveryDispatcher dispatcher;
    private Endpoint endpoint;

    private record Published(String topic, DeliveryMessage message) {}

    @BeforeEach
    void setUp() {
        endpoint = new Endpoint();
        endpoint.setId(UUID.randomUUID());
        endpoint.setMaxConcurrency(5);
        endpoint.setState(EndpointState.ACTIVE);
        when(endpoints.findById(endpoint.getId())).thenReturn(Optional.of(endpoint));
        when(publisher.publishTo(any(), any())).thenAnswer(call -> {
            published.add(new Published(call.getArgument(0), call.getArgument(1)));
            return CompletableFuture.completedFuture(null);
        });
    }

    @AfterEach
    void tearDown() {
        dispatcher.shutdown();
    }

    /** Random 0.5 means no jitter, so the times in the assertions are exact. */
    private void start(WebhookSender sender, int maxAttempts, Clock clock) {
        RetryPolicy policy = new ExponentialTierPolicy(clock, maxAttempts, () -> 0.5);
        BreakerStore breaker = mock(BreakerStore.class);
        when(breaker.tryAcquire(any())).thenReturn(BreakerPermit.ALLOW);
        dispatcher = new DeliveryDispatcher(endpoints, sender, deliveries, policy, publisher, breaker, mock(AlertService.class), 100);
    }

    private DeliveryMessage first() {
        return DeliveryMessage.firstAttempt(UUID.randomUUID(), endpoint.getId(), UUID.randomUUID(),
                "payment.succeeded", "{}", START);
    }

    private List<DeliveryOutcome> recordedOutcomes(int expected) {
        ArgumentCaptor<DeliveryOutcome> captor = ArgumentCaptor.forClass(DeliveryOutcome.class);
        verify(deliveries, org.mockito.Mockito.times(expected)).record(any(), captor.capture());
        return captor.getAllValues();
    }

    @Test
    void failsTwiceThenSucceeds() {
        // The sender answers 503, 503, 200, like endpoint E1 in the worked example.
        List<DeliveryOutcome> script = List.of(
                new DeliveryOutcome.Retryable(503, "http 503", null),
                new DeliveryOutcome.Retryable(503, "http 503", null),
                new DeliveryOutcome.Success(200, 4));
        int[] calls = {0};
        // The clock sits at the time of each attempt: 0 s, then 5 s, then 65 s (5 s + 60 s).
        Instant[] attemptTimes = {START, START.plusSeconds(5), START.plusSeconds(65)};
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return attemptTimes[Math.max(0, calls[0] - 1)]; }
        };
        start((m, e, h) -> script.get(calls[0]++), 5, clock);

        DeliveryMessage message = first();
        dispatcher.dispatch(message).join();
        assertThat(published).hasSize(1);
        assertThat(published.get(0).topic()).isEqualTo(KafkaTopicConfig.RETRY_5S);
        assertThat(published.get(0).message().attempt()).isEqualTo(2);
        assertThat(published.get(0).message().notBefore()).isEqualTo(START.plusSeconds(5));

        dispatcher.dispatch(published.get(0).message()).join();
        assertThat(published).hasSize(2);
        assertThat(published.get(1).topic()).isEqualTo(KafkaTopicConfig.RETRY_1M);
        assertThat(published.get(1).message().attempt()).isEqualTo(3);
        assertThat(published.get(1).message().notBefore()).isEqualTo(START.plusSeconds(65));

        dispatcher.dispatch(published.get(1).message()).join();
        assertThat(published).hasSize(2);   // success: nothing more is queued, and nothing goes to the dead-letter topic

        assertThat(recordedOutcomes(3)).containsExactlyElementsOf(script);
        assertThat(published).allSatisfy(p -> assertThat(p.message().deliveryId()).isEqualTo(message.deliveryId()));
    }

    @Test
    void failsEveryTimeThenEndsInTheDeadLetterTopicAfterTheLastAttempt() {
        start((m, e, h) -> new DeliveryOutcome.Retryable(503, "http 503", null), 5, Clock.fixed(START, ZoneOffset.UTC));

        DeliveryMessage message = first();
        dispatcher.dispatch(message).join();
        for (int attempt = 2; attempt <= 5; attempt++) {
            dispatcher.dispatch(published.get(published.size() - 1).message()).join();
        }

        assertThat(published).extracting(Published::topic).containsExactly(
                KafkaTopicConfig.RETRY_5S, KafkaTopicConfig.RETRY_1M, KafkaTopicConfig.RETRY_10M, KafkaTopicConfig.RETRY_1H,
                KafkaTopicConfig.DLQ);
        assertThat(published.get(4).message().attempt()).isEqualTo(5);   // the dead letter is the message of the last try

        List<DeliveryOutcome> recorded = recordedOutcomes(5);
        assertThat(recorded.subList(0, 4)).allMatch(o -> o instanceof DeliveryOutcome.Retryable);
        assertThat(recorded.get(4)).isInstanceOf(DeliveryOutcome.Permanent.class);
    }

    @Test
    void aPermanentFailureGoesStraightToTheDeadLetterTopicWithoutRetry() {
        start((m, e, h) -> new DeliveryOutcome.Permanent(404, "http 404"), 5, Clock.fixed(START, ZoneOffset.UTC));

        dispatcher.dispatch(first()).join();

        assertThat(published).extracting(Published::topic).containsExactly(KafkaTopicConfig.DLQ);
        verify(deliveries, atLeastOnce()).record(any(), eq(new DeliveryOutcome.Permanent(404, "http 404")));
    }
}
