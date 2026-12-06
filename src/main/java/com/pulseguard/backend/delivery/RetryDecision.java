package com.pulseguard.backend.delivery;

import java.time.Instant;

/**
 * Where a failed delivery goes next.
 *
 * @param topic     the retry topic to publish to
 * @param notBefore the earliest time the next attempt may run
 */
public record RetryDecision(String topic, Instant notBefore) {}
