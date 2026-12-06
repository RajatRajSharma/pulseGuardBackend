package com.pulseguard.backend.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

import java.util.List;

@Configuration
public class KafkaTopicConfig {

    public static final String WEBHOOK_EVENTS = "webhook-events";
    public static final String RETRY_5S = "webhook-retry-5s";
    public static final String RETRY_1M = "webhook-retry-1m";
    public static final String RETRY_10M = "webhook-retry-10m";
    public static final String RETRY_1H = "webhook-retry-1h";
    public static final String DLQ = "webhook-dlq";

    /** Every retry topic, in the order of their waiting time. */
    public static final List<String> RETRY_TOPICS = List.of(RETRY_5S, RETRY_1M, RETRY_10M, RETRY_1H);

    /**
     * Spring creates this topic at startup if it does not exist.
     * - 6 partitions: up to 6 consumers can read in parallel. Messages with the same key (the endpoint id)
     *   always go to the same partition, so one endpoint's messages stay in order.
     * - 1 replica: the dev setup has a single broker. A production cluster needs 3 (and min.insync.replicas=2).
     */
    @Bean
    NewTopic webhookEventsTopic() {
        return TopicBuilder.name(WEBHOOK_EVENTS)
                .partitions(6)
                .replicas(1)
                .build();
    }

    // One topic per wait time, so a long wait never holds up a short one. Fewer partitions than the main topic
    // because retries are a small share of the traffic. The key is still the endpoint id.
    @Bean
    NewTopic retry5sTopic() {
        return TopicBuilder.name(RETRY_5S).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic retry1mTopic() {
        return TopicBuilder.name(RETRY_1M).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic retry10mTopic() {
        return TopicBuilder.name(RETRY_10M).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic retry1hTopic() {
        return TopicBuilder.name(RETRY_1H).partitions(3).replicas(1).build();
    }

    // Dead-letter topic: deliveries that failed for good, and messages that could not be read.
    // Kafka keeps messages for the default retention (7 days), so replay must happen within that time.
    @Bean
    NewTopic dlqTopic() {
        return TopicBuilder.name(DLQ).partitions(3).replicas(1).build();
    }
}
