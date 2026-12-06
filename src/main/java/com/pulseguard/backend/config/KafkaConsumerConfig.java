package com.pulseguard.backend.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
public class KafkaConsumerConfig {

    /**
     * What happens when the listener throws (for example the database is down).
     * The same message is read again after 1 second, with no limit on the number of tries, so the offset
     * is never committed for a message that was not saved. The partition waits until the problem is fixed.
     * The default handler would give up after 10 tries and skip the message, which would lose the delivery.
     */
    @Bean
    CommonErrorHandler kafkaErrorHandler() {
        return new DefaultErrorHandler(new FixedBackOff(1000L, FixedBackOff.UNLIMITED_ATTEMPTS));
    }
}
