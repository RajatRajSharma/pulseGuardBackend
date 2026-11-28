package com.pulseguard.backend.port;

import java.time.Duration;
import java.util.UUID;

/** Limits how many requests one tenant may make inside a time window, across all servers. */
public interface RateLimiter {

    /** Counts this request against the tenant's budget and says whether it may go on. */
    RateLimitDecision tryAcquire(UUID tenantId, int limit, Duration window);
}
