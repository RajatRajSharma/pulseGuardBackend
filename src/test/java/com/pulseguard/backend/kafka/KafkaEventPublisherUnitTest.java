package com.pulseguard.backend.kafka;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.delivery.DeliveryMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Checks what we hand to Kafka, with a fake KafkaTemplate (no broker needed). */
class KafkaEventPublisherUnitTest {

    private final JsonMapper mapper = JsonMapper.builder().build();
    private KafkaTemplate<String, String> kafka;
    private KafkaEventPublisher publisher;

    private final DeliveryMessage message = DeliveryMessage.firstAttempt(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            "payment.succeeded", "{\"amount\": 100,  \"note\":\"keep   my spaces\"}", Instant.parse("2026-11-29T10:00:00Z"));

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        kafka = mock(KafkaTemplate.class);
        publisher = new KafkaEventPublisher(kafka, mapper);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendsToTheTopicWithTheEndpointIdAsKey() {
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        publisher.publish(message).join();

        verify(kafka).send(eq(KafkaTopicConfig.WEBHOOK_EVENTS), eq(message.endpointId().toString()), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishToSendsToTheGivenTopicWithTheEndpointIdAsKey() {
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        publisher.publishTo(KafkaTopicConfig.RETRY_1M, message).join();

        verify(kafka).send(eq(KafkaTopicConfig.RETRY_1M), eq(message.endpointId().toString()), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishRawSendsTheTextUnchangedWithHeaders() {
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        publisher.publishRaw(KafkaTopicConfig.DLQ, "k", "not json at all", Map.of("x-error", "unreadable")).join();

        ArgumentCaptor<ProducerRecord<String, String>> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafka).send(sent.capture());
        assertThat(sent.getValue().topic()).isEqualTo(KafkaTopicConfig.DLQ);
        assertThat(sent.getValue().key()).isEqualTo("k");
        assertThat(sent.getValue().value()).isEqualTo("not json at all");
        assertThat(new String(sent.getValue().headers().lastHeader("x-error").value())).isEqualTo("unreadable");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theJsonKeepsEveryFieldAndThePayloadTextExactly() {
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        publisher.publish(message).join();

        ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
        verify(kafka).send(anyString(), anyString(), value.capture());
        JsonNode json = mapper.readTree(value.getValue());
        assertThat(json.get("eventId").asString()).isEqualTo(message.eventId().toString());
        assertThat(json.get("endpointId").asString()).isEqualTo(message.endpointId().toString());
        assertThat(json.get("tenantId").asString()).isEqualTo(message.tenantId().toString());
        assertThat(json.get("eventType").asString()).isEqualTo("payment.succeeded");
        assertThat(json.get("attempt").asInt()).isEqualTo(1);
        assertThat(json.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(json.get("payloadJson").asString()).isEqualTo(message.payloadJson());   // same bytes: the signature depends on it
    }

    @Test
    @SuppressWarnings("unchecked")
    void theFutureFailsWhenTheBrokerRejectsTheMessage() {
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("not enough replicas")));

        assertThat(publisher.publish(message)).isCompletedExceptionally();
    }

    @Test
    void aFailureWhileSendingIsReportedThroughTheFutureNotThrown() {
        when(kafka.send(anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("metadata timeout"));

        assertThat(publisher.publish(message)).isCompletedExceptionally();
    }
}
