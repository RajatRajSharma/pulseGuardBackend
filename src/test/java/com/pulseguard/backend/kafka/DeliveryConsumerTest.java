package com.pulseguard.backend.kafka;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.port.WebhookSender;
import com.pulseguard.backend.repository.DeliveryRepository;
import com.pulseguard.backend.repository.EndpointRepository;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.kafka.support.Acknowledgment;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DeliveryConsumerTest {

    private final JsonMapper mapper = JsonMapper.builder().build();
    private EndpointRepository endpoints;
    private WebhookSender sender;
    private DeliveryRepository deliveries;
    private Acknowledgment ack;
    private DeliveryConsumer consumer;

    @BeforeEach
    void setUp() {
        endpoints = mock(EndpointRepository.class);
        sender = mock(WebhookSender.class);
        deliveries = mock(DeliveryRepository.class);
        ack = mock(Acknowledgment.class);
        consumer = new DeliveryConsumer(mapper, endpoints, sender, deliveries);
    }

    private DeliveryMessage message() {
        return DeliveryMessage.firstAttempt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "payment.succeeded", "{\"amount\":10}", Instant.parse("2026-12-01T10:00:00.123456Z"));
    }

    private ConsumerRecord<String, String> recordOf(String value) {
        return new ConsumerRecord<>(KafkaTopicConfig.WEBHOOK_EVENTS, 0, 7L, "key", value);
    }

    private Endpoint endpoint(EndpointState state) {
        Endpoint endpoint = new Endpoint();
        endpoint.setState(state);
        return endpoint;
    }

    @Test
    void sendsSavesTheResultAndOnlyThenCommitsTheOffset() {
        DeliveryMessage message = message();
        Endpoint endpoint = endpoint(EndpointState.ACTIVE);
        DeliveryOutcome outcome = new DeliveryOutcome.Success(200, 15);
        when(endpoints.findById(message.endpointId())).thenReturn(Optional.of(endpoint));
        when(sender.send(any(DeliveryMessage.class), any(Endpoint.class))).thenReturn(outcome);

        consumer.onMessage(recordOf(mapper.writeValueAsString(message)), ack);

        InOrder order = inOrder(sender, deliveries, ack);
        order.verify(sender).send(message, endpoint);
        order.verify(deliveries).record(message, outcome);
        order.verify(ack).acknowledge();
    }

    @Test
    void retryableOutcomeIsSavedAndCommitted() {
        DeliveryMessage message = message();
        DeliveryOutcome outcome = new DeliveryOutcome.Retryable(500, "HTTP 500", null);
        when(endpoints.findById(message.endpointId())).thenReturn(Optional.of(endpoint(EndpointState.ACTIVE)));
        when(sender.send(any(DeliveryMessage.class), any(Endpoint.class))).thenReturn(outcome);

        consumer.onMessage(recordOf(mapper.writeValueAsString(message)), ack);

        verify(deliveries).record(message, outcome);
        verify(ack).acknowledge();
    }

    @Test
    void unknownEndpointIsSavedAsPermanentWithoutSending() {
        DeliveryMessage message = message();
        when(endpoints.findById(message.endpointId())).thenReturn(Optional.empty());

        consumer.onMessage(recordOf(mapper.writeValueAsString(message)), ack);

        verifyNoInteractions(sender);
        verify(deliveries).record(message, new DeliveryOutcome.Permanent(0, "endpoint not found"));
        verify(ack).acknowledge();
    }

    @Test
    void disabledEndpointIsNotCalled() {
        DeliveryMessage message = message();
        when(endpoints.findById(message.endpointId())).thenReturn(Optional.of(endpoint(EndpointState.DISABLED)));

        consumer.onMessage(recordOf(mapper.writeValueAsString(message)), ack);

        verifyNoInteractions(sender);
        verify(deliveries).record(message, new DeliveryOutcome.Permanent(0, "endpoint disabled"));
        verify(ack).acknowledge();
    }

    @Test
    void unreadableMessageIsSkippedSoItCannotBlockThePartition() {
        consumer.onMessage(recordOf("this is not json"), ack);

        verifyNoInteractions(endpoints, sender, deliveries);
        verify(ack).acknowledge();
    }

    @Test
    void offsetIsNotCommittedWhenSavingFails() {
        DeliveryMessage message = message();
        when(endpoints.findById(message.endpointId())).thenReturn(Optional.of(endpoint(EndpointState.ACTIVE)));
        when(sender.send(any(DeliveryMessage.class), any(Endpoint.class))).thenReturn(new DeliveryOutcome.Success(200, 1));
        doThrow(new IllegalStateException("db down")).when(deliveries).record(any(), any());

        assertThatThrownBy(() -> consumer.onMessage(recordOf(mapper.writeValueAsString(message)), ack))
                .isInstanceOf(IllegalStateException.class);

        verify(ack, never()).acknowledge();   // Kafka will hand the message out again
        assertThat(message).isNotNull();
    }
}
