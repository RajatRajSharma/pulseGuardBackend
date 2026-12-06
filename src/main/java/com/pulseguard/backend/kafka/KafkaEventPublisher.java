package com.pulseguard.backend.kafka;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.port.EventPublisher;
import com.pulseguard.backend.port.RetryPublisher;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.CompletableFuture;

@Component
public class KafkaEventPublisher implements EventPublisher, RetryPublisher {

    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper mapper;

    public KafkaEventPublisher(KafkaTemplate<String, String> kafka, ObjectMapper mapper) {
        this.kafka = kafka;
        this.mapper = mapper;
    }

    @Override
    public CompletableFuture<Void> publish(DeliveryMessage message) {
        return publishTo(KafkaTopicConfig.WEBHOOK_EVENTS, message);
    }

    @Override
    public CompletableFuture<Void> publishTo(String topic, DeliveryMessage message) {
        try {
            // Step 1: turn the message into JSON text. payloadJson is already a string, so it is copied as it is.
            String json = mapper.writeValueAsString(message);

            // Step 2: the key is the endpoint id. Kafka picks the partition from the key, so all messages
            //         for one endpoint land in the same partition and keep their order.
            //         With acks=all the future completes only after the broker has stored the message.
            return kafka.send(topic, message.endpointId().toString(), json)
                    .thenAccept(result -> { });
        } catch (RuntimeException e) {
            // Step 3: report a failure through the future too, so the caller handles one kind of failure only.
            return CompletableFuture.failedFuture(e);
        }
    }
}
