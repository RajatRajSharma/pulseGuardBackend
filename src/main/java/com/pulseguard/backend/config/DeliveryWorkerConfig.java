package com.pulseguard.backend.config;

import com.pulseguard.backend.delivery.DeliveryDispatcher;
import com.pulseguard.backend.delivery.ExponentialTierPolicy;
import com.pulseguard.backend.delivery.RetryPolicy;
import com.pulseguard.backend.kafka.DeliveryPollLoop;
import org.apache.kafka.clients.consumer.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

@Configuration
public class DeliveryWorkerConfig {

    @Bean
    RetryPolicy retryPolicy(Clock clock, @Value("${pulseguard.delivery.retry.max-attempts:5}") int maxAttempts) {
        return new ExponentialTierPolicy(clock, maxAttempts, () -> ThreadLocalRandom.current().nextDouble());
    }

    @Bean
    @SuppressWarnings("unchecked")
    DeliveryPollLoop deliveryPollLoop(ConsumerFactory<?, ?> consumerFactory,
                                      ObjectMapper mapper,
                                      DeliveryDispatcher dispatcher,
                                      @Value("${pulseguard.delivery.consumer.enabled:true}") boolean enabled,
                                      @Value("${pulseguard.delivery.pause-above:1000}") int pauseAbove,
                                      @Value("${pulseguard.delivery.resume-below:500}") int resumeBelow,
                                      @Value("${pulseguard.delivery.drain-timeout:10s}") Duration drainTimeout) {
        // The consumer factory is built from spring.kafka.consumer.* with String keys and values.
        return new DeliveryPollLoop(
                () -> (Consumer<String, String>) consumerFactory.createConsumer(),
                mapper,
                dispatcher,
                new DeliveryPollLoop.Settings(enabled, Duration.ofMillis(200), pauseAbove, resumeBelow,
                        drainTimeout, Duration.ofSeconds(1)));
    }
}
