package com.pulseguard.backend.exception;

import java.time.Duration;

/** The tenant sent more requests than its limit allows. Answered with 429. */
public class RateLimitedException extends RuntimeException {

    private final Duration retryAfter;

    public RateLimitedException(Duration retryAfter) {
        super("Rate limit exceeded");
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
