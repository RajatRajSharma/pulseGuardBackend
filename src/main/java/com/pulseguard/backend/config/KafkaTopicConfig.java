package com.pulseguard.backend.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class KafkaTopicConfig {

    public static final String WEBHOOK_EVENTS = "webhook-events";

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
}
