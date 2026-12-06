package com.pulseguard.backend.config;

import com.pulseguard.backend.delivery.DeliveryDispatcher;
import com.pulseguard.backend.delivery.ExponentialTierPolicy;
import com.pulseguard.backend.delivery.RetryPolicy;
import com.pulseguard.backend.kafka.DeliveryPollLoop;
import com.pulseguard.backend.port.RetryPublisher;
import org.apache.kafka.clients.consumer.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

@Configuration
public class DeliveryWorkerConfig {

    @Bean
    RetryPolicy retryPolicy(Clock clock, @Value("${pulseguard.delivery.retry.max-attempts:5}") int maxAttempts) {
        return new ExponentialTierPolicy(clock, maxAttempts, () -> ThreadLocalRandom.current().nextDouble());
    }

    /** Reads new events from the main topic. */
    @Bean
    @SuppressWarnings("unchecked")
    DeliveryPollLoop deliveryPollLoop(ConsumerFactory<?, ?> consumerFactory,
                                      ObjectMapper mapper,
                                      DeliveryDispatcher dispatcher,
                                      RetryPublisher deadLetters,
                                      Clock clock,
                                      @Value("${pulseguard.delivery.consumer.enabled:true}") boolean enabled,
                                      @Value("${pulseguard.delivery.pause-above:1000}") int pauseAbove,
                                      @Value("${pulseguard.delivery.resume-below:500}") int resumeBelow,
                                      @Value("${pulseguard.delivery.drain-timeout:10s}") Duration drainTimeout) {
        // The consumer factory is built from spring.kafka.consumer.* with String keys and values.
        return new DeliveryPollLoop(
                () -> (Consumer<String, String>) consumerFactory.createConsumer(),
                mapper, dispatcher, deadLetters, clock,
                new DeliveryPollLoop.Settings(enabled, "delivery-poll", List.of(KafkaTopicConfig.WEBHOOK_EVENTS),
                        Duration.ofMillis(200), pauseAbove, resumeBelow, drainTimeout, Duration.ofSeconds(1)));
    }

    /**
     * Reads the retry topics. It is the same loop; it holds back each message until its {@code notBefore} time.
     * It has its own consumer group, because a group must not mix loops that read different topics.
     */
    @Bean
    @SuppressWarnings("unchecked")
    DeliveryPollLoop retryPollLoop(ConsumerFactory<?, ?> consumerFactory,
                                   ObjectMapper mapper,
                                   DeliveryDispatcher dispatcher,
                                   RetryPublisher deadLetters,
                                   Clock clock,
                                   @Value("${spring.kafka.consumer.group-id}") String groupId,
                                   @Value("${pulseguard.delivery.consumer.enabled:true}") boolean enabled,
                                   @Value("${pulseguard.delivery.pause-above:1000}") int pauseAbove,
                                   @Value("${pulseguard.delivery.resume-below:500}") int resumeBelow,
                                   @Value("${pulseguard.delivery.drain-timeout:10s}") Duration drainTimeout) {
        return new DeliveryPollLoop(
                () -> (Consumer<String, String>) consumerFactory.createConsumer(groupId + "-retry", "-retry"),
                mapper, dispatcher, deadLetters, clock,
                new DeliveryPollLoop.Settings(enabled, "retry-poll", KafkaTopicConfig.RETRY_TOPICS,
                        Duration.ofMillis(200), pauseAbove, resumeBelow, drainTimeout, Duration.ofSeconds(1)));
    }
}
