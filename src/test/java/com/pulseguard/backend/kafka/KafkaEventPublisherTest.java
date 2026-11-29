package com.pulseguard.backend.kafka;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.delivery.DeliveryMessage;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs against a real Kafka broker in Docker. */
@Testcontainers
class KafkaEventPublisherTest {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.0");

    private final JsonMapper mapper = JsonMapper.builder().build();

    private KafkaEventPublisher newPublisher() {
        // the same safety settings as application.properties
        Map<String, Object> props = Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        return new KafkaEventPublisher(new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(props)), mapper);
    }

    private List<ConsumerRecord<String, String>> readAll(int expected) {
        Map<String, Object> props = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(KafkaTopicConfig.WEBHOOK_EVENTS));
            long deadline = System.currentTimeMillis() + 20_000;
            while (records.size() < expected && System.currentTimeMillis() < deadline) {
                consumer.poll(Duration.ofMillis(500)).forEach(records::add);
            }
        }
        return records;
    }

    private DeliveryMessage messageFor(UUID endpointId, String payloadJson) {
        return DeliveryMessage.firstAttempt(UUID.randomUUID(), endpointId, UUID.randomUUID(),
                "payment.succeeded", payloadJson, Instant.now());
    }

    @Test
    void messagesForOneEndpointShareTheKeyAndThePartitionAndKeepThePayloadBytes() throws Exception {
        UUID endpointId = UUID.randomUUID();
        String payload = "{\"amount\": 100,  \"note\":\"keep   my spaces\"}";
        KafkaEventPublisher publisher = newPublisher();

        for (int i = 0; i < 5; i++) {
            publisher.publish(messageFor(endpointId, payload)).get(15, TimeUnit.SECONDS);   // returns only after the broker's ack
        }

        List<ConsumerRecord<String, String>> records = readAll(5).stream()
                .filter(r -> r.key().equals(endpointId.toString()))
                .toList();
        assertThat(records).hasSize(5);
        assertThat(records).extracting(ConsumerRecord::partition).containsOnly(records.get(0).partition());   // same key, same partition
        assertThat(mapper.readTree(records.get(0).value()).get("payloadJson").asString()).isEqualTo(payload);
    }

    @Test
    void differentEndpointsAreSpreadOverThePartitions() throws Exception {
        KafkaEventPublisher publisher = newPublisher();
        List<UUID> endpoints = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            UUID endpointId = UUID.randomUUID();
            endpoints.add(endpointId);
            publisher.publish(messageFor(endpointId, "{}")).get(15, TimeUnit.SECONDS);
        }

        long partitionsUsed = readAll(30).stream()
                .filter(r -> endpoints.contains(UUID.fromString(r.key())))
                .map(ConsumerRecord::partition)
                .distinct()
                .count();

        assertThat(partitionsUsed).isGreaterThan(1);
    }
}
