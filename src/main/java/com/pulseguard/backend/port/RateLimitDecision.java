package com.pulseguard.backend.port;

import java.time.Duration;

/**
 * The answer of {@link RateLimiter#tryAcquire}.
 *
 * @param allowed    true if this request may go on
 * @param remaining  how many more requests fit in the current window (0 when blocked)
 * @param retryAfter when blocked: how long until a slot opens; zero when allowed
 */
public record RateLimitDecision(boolean allowed, long remaining, Duration retryAfter) {}
