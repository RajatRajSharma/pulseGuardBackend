package com.pulseguard.backend.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Spring Boot already builds the Lettuce connection and a StringRedisTemplate from the
 * "spring.data.redis.*" properties (host, port, timeouts), so no connection bean is needed here.
 * This class only registers our own Redis-related settings.
 */
@Configuration
@EnableConfigurationProperties(IdempotencyProperties.class)
public class RedisConfig {
}
