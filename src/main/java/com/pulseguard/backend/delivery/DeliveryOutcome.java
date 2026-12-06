package com.pulseguard.backend.delivery;

import java.time.Duration;

/**
 * The result of one delivery attempt. Every attempt ends as exactly one of these three,
 * so a {@code switch} over it must handle all cases and the compiler checks that.
 */
public sealed interface DeliveryOutcome {

    /** The receiver answered 2xx. */
    record Success(int status, long latencyMs) implements DeliveryOutcome {}

    /**
     * The attempt failed but trying again later may work.
     *
     * @param status         HTTP status, or {@code null} when there was no response (timeout, connection error)
     * @param reason         short text for logs and the attempt record
     * @param retryAfterHint delay the receiver asked for with {@code Retry-After}, or {@code null} if none
     */
    record Retryable(Integer status, String reason, Duration retryAfterHint) implements DeliveryOutcome {}

    /**
     * The attempt failed and retrying cannot help (for example 404, or a redirect).
     *
     * @param status HTTP status, or 0 when there was no response
     */
    record Permanent(int status, String reason) implements DeliveryOutcome {}
}
