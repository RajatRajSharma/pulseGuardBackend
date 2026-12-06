package com.pulseguard.backend.port;

/** What the circuit breaker of an endpoint looks like after a result was reported. */
public enum BreakerState {
    /** Calls are going through. */
    CLOSED,
    /** Calls are being refused until the cooldown is over and a probe works. */
    OPEN
}
