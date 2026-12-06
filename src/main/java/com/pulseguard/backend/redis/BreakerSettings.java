package com.pulseguard.backend.redis;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** Settings under "pulseguard.breaker.*" in application.properties. */
@ConfigurationProperties(prefix = "pulseguard.breaker")
public record BreakerSettings(

        // Failures in a row that open the breaker.
        @DefaultValue("10") int failureThreshold,

        // How long an opened breaker waits before the probe. It doubles each time the probe fails.
        @DefaultValue("60s") Duration baseCooldown,

        // The cooldown never grows beyond this.
        @DefaultValue("30m") Duration maxCooldown,

        // A probe that has not reported back after this time is given up, and another worker may probe.
        @DefaultValue("30s") Duration probeTimeout
) {}
