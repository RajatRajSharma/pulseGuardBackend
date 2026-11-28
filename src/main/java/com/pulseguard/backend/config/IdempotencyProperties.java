package com.pulseguard.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** Settings under "pulseguard.idempotency.*" in application.properties. */
@ConfigurationProperties(prefix = "pulseguard.idempotency")
public record IdempotencyProperties(

        // Lifetime of the IN_PROGRESS marker. If the app crashes mid-request, the key unlocks itself after this time.
        @DefaultValue("5m") Duration inProgressTtl,

        // How long a finished key keeps answering "duplicate". After this, the same key is treated as new.
        @DefaultValue("24h") Duration resultTtl
) {}
