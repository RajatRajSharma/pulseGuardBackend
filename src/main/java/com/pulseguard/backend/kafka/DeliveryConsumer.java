package com.pulseguard.backend.kafka;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.delivery.DeliveryDispatcher;
import com.pulseguard.backend.delivery.DeliveryMessage;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Reads a batch of delivery jobs from Kafka, delivers them in parallel and commits the offset after the whole batch is saved.
 *
 * Committing only after every result is stored means a crash can repeat a delivery but never lose one
 * (at-least-once). The attempt row is unique per (delivery, attempt number), so the second save changes nothing.
 *
 * Known limit: the commit waits for the slowest message of the batch, so one slow endpoint delays the commit
 * (not the other deliveries). Committing message by message needs the offset tracker.
 */
@Component
public class DeliveryConsumer {

    private static final Logger log = LoggerFactory.getLogger(DeliveryConsumer.class);

    private final ObjectMapper mapper;
    private final DeliveryDispatcher dispatcher;

    public DeliveryConsumer(ObjectMapper mapper, DeliveryDispatcher dispatcher) {
        this.mapper = mapper;
        this.dispatcher = dispatcher;
    }

    // autoStartup lets tests switch the consumer off, so they do not need a Kafka broker.
    @KafkaListener(topics = KafkaTopicConfig.WEBHOOK_EVENTS,
            autoStartup = "${pulseguard.delivery.consumer.enabled:true}")
    public void onMessages(List<ConsumerRecord<String, String>> records, Acknowledgment ack) {
        List<CompletableFuture<Void>> running = new ArrayList<>();
        for (ConsumerRecord<String, String> record : records) {
            DeliveryMessage message = parse(record);
            if (message != null) {
                running.add(dispatcher.dispatch(message));   // returns at once; the delivery runs on its own virtual thread
            }
        }

        // Wait for every delivery. If one failed, join() throws: the offset is not committed and the error handler
        // reads the batch again. Deliveries that already succeeded are repeated, which the unique attempt key absorbs.
        CompletableFuture.allOf(running.toArray(CompletableFuture[]::new)).join();

        // Last step on purpose: commit only after all results are stored.
        ack.acknowledge();
    }

    /** Returns null for a message that cannot be read. */
    private DeliveryMessage parse(ConsumerRecord<String, String> record) {
        try {
            return mapper.readValue(record.value(), DeliveryMessage.class);
        } catch (JacksonException e) {
            // A message that cannot be read will never become readable. Skip it, otherwise it blocks its partition forever.
            log.error("Skipping unreadable message at {}-{}@{}", record.topic(), record.partition(), record.offset(), e);
            return null;
        }
    }
}
