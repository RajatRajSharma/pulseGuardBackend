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
     * The same records are read again after 1 second, with no limit on the number of tries, so the offset
     * is never committed for records that were not saved. The partition waits until the problem is fixed.
     * The default handler would give up after 10 tries and skip the records, which would lose deliveries.
     */
    @Bean
    CommonErrorHandler kafkaErrorHandler() {
        return new DefaultErrorHandler(new FixedBackOff(1000L, FixedBackOff.UNLIMITED_ATTEMPTS));
    }
}
