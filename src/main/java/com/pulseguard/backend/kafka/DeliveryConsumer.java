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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Reads delivery jobs from Kafka and calls the endpoints, one message at a time.
 *
 * The offset is committed only after the result is saved in the database. If the app stops in between,
 * Kafka hands the message out again: the endpoint may be called twice, but a delivery is never lost
 * (at-least-once). The attempt row is unique per (delivery, attempt number), so the second save changes nothing.
 */
@Component
public class DeliveryConsumer {

    private static final Logger log = LoggerFactory.getLogger(DeliveryConsumer.class);

    private final ObjectMapper mapper;
    private final EndpointRepository endpoints;
    private final WebhookSender sender;
    private final DeliveryRepository deliveries;

    public DeliveryConsumer(ObjectMapper mapper, EndpointRepository endpoints,
                            WebhookSender sender, DeliveryRepository deliveries) {
        this.mapper = mapper;
        this.endpoints = endpoints;
        this.sender = sender;
        this.deliveries = deliveries;
    }

    // autoStartup lets tests switch the consumer off, so they do not need a Kafka broker.
    @KafkaListener(topics = KafkaTopicConfig.WEBHOOK_EVENTS,
            autoStartup = "${pulseguard.delivery.consumer.enabled:true}")
    public void onMessage(ConsumerRecord<String, String> record, Acknowledgment ack) {
        DeliveryMessage message;
        try {
            message = mapper.readValue(record.value(), DeliveryMessage.class);
        } catch (JacksonException e) {
            // A message that cannot be read will never become readable. Skip it, otherwise it blocks its partition forever.
            log.error("Skipping unreadable message at {}-{}@{}", record.topic(), record.partition(), record.offset(), e);
            ack.acknowledge();
            return;
        }

        deliveries.record(message, deliver(message));

        // Last step on purpose: commit the offset only after the result is stored.
        // If record() throws, this line is not reached, the error handler re-reads the same message and tries again.
        ack.acknowledge();
    }

    private DeliveryOutcome deliver(DeliveryMessage message) {
        Endpoint endpoint = endpoints.findById(message.endpointId()).orElse(null);
        if (endpoint == null) {
            return new DeliveryOutcome.Permanent(0, "endpoint not found");
        }
        if (endpoint.getState() == EndpointState.DISABLED) {
            return new DeliveryOutcome.Permanent(0, "endpoint disabled");
        }
        return sender.send(message, endpoint);
    }
}
