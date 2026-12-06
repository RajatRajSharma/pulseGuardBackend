package com.pulseguard.backend.port;

import java.util.UUID;

/**
 * Remembers, for every endpoint and for all servers together, whether it is healthy.
 * After enough failures in a row the breaker opens and calls are skipped for a cooldown;
 * then one test call (the probe) decides whether it closes again.
 */
public interface BreakerStore {

    /** Asks before a call. A PROBE must be followed by recordSuccess or recordFailure. */
    BreakerPermit tryAcquire(UUID endpointId);

    /** The call failed in a way that says the endpoint is unhealthy (timeout, connection error, 5xx). */
    void recordFailure(UUID endpointId);

    /** The call showed that the endpoint is reachable. */
    void recordSuccess(UUID endpointId);
}
