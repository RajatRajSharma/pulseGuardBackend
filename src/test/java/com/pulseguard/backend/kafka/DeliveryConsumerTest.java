package com.pulseguard.backend.kafka;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.delivery.DeliveryDispatcher;
import com.pulseguard.backend.delivery.DeliveryMessage;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.Acknowledgment;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DeliveryConsumerTest {

    private final JsonMapper mapper = JsonMapper.builder().build();
    private DeliveryDispatcher dispatcher;
    private Acknowledgment ack;
    private DeliveryConsumer consumer;

    @BeforeEach
    void setUp() {
        dispatcher = mock(DeliveryDispatcher.class);
        ack = mock(Acknowledgment.class);
        consumer = new DeliveryConsumer(mapper, dispatcher);
    }

    private DeliveryMessage message() {
        return DeliveryMessage.firstAttempt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "payment.succeeded", "{\"amount\":10}", Instant.parse("2026-12-01T10:00:00.123456Z"));
    }

    private ConsumerRecord<String, String> recordOf(long offset, String value) {
        return new ConsumerRecord<>(KafkaTopicConfig.WEBHOOK_EVENTS, 0, offset, "key", value);
    }

    @Test
    void dispatchesEveryMessageAndCommitsOnceAfterAllAreDone() {
        DeliveryMessage a = message();
        DeliveryMessage b = message();
        when(dispatcher.dispatch(any())).thenReturn(CompletableFuture.completedFuture(null));

        consumer.onMessages(List.of(recordOf(1, mapper.writeValueAsString(a)), recordOf(2, mapper.writeValueAsString(b))), ack);

        var order = inOrder(dispatcher, ack);
        order.verify(dispatcher).dispatch(a);
        order.verify(dispatcher).dispatch(b);
        order.verify(ack).acknowledge();
        verify(ack, times(1)).acknowledge();
    }

    @Test
    void doesNotCommitWhileADeliveryIsStillRunning() {
        CompletableFuture<Void> running = new CompletableFuture<>();
        when(dispatcher.dispatch(any())).thenReturn(running);

        Thread caller = Thread.ofPlatform().start(() ->
                consumer.onMessages(List.of(recordOf(1, mapper.writeValueAsString(message()))), ack));

        try {
            caller.join(300);
            verify(ack, never()).acknowledge();   // still waiting for the delivery
            running.complete(null);
            caller.join(2000);
            verify(ack).acknowledge();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void unreadableMessageIsSkippedAndTheRestOfTheBatchStillRuns() {
        DeliveryMessage good = message();
        when(dispatcher.dispatch(any())).thenReturn(CompletableFuture.completedFuture(null));

        consumer.onMessages(List.of(recordOf(1, "this is not json"), recordOf(2, mapper.writeValueAsString(good))), ack);

        verify(dispatcher, times(1)).dispatch(good);
        verify(ack).acknowledge();
    }

    @Test
    void batchWithOnlyUnreadableMessagesIsCommitted() {
        consumer.onMessages(List.of(recordOf(1, "nope")), ack);

        verifyNoInteractions(dispatcher);
        verify(ack).acknowledge();
    }

    @Test
    void offsetIsNotCommittedWhenADeliveryFails() {
        when(dispatcher.dispatch(any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("db down")));

        assertThatThrownBy(() -> consumer.onMessages(List.of(recordOf(1, mapper.writeValueAsString(message()))), ack))
                .hasRootCauseInstanceOf(IllegalStateException.class);

        verify(ack, never()).acknowledge();   // Kafka will hand the records out again
    }
}
