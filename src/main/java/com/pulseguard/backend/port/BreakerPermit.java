package com.pulseguard.backend.port;

/** The answer of the circuit breaker to "may I call this endpoint now?". */
public enum BreakerPermit {
    /** Healthy: call it. */
    ALLOW,
    /** The endpoint was failing and its cooldown is over: this is the one test call. Report its result. */
    PROBE,
    /** The endpoint is failing: do not call it. */
    REJECT
}
