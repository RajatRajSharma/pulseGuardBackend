package com.pulseguard.backend.delivery;

import java.io.IOException;
import java.time.Duration;

/**
 * Turns an HTTP status or an exception into a {@link DeliveryOutcome} (LLD §7.4).
 * Pure functions with no state, so they can be unit tested without Spring or a network.
 */
public final class ErrorClassifier {

    private ErrorClassifier() {}

    /**
     * Classifies a response.
     *
     * @param retryAfter raw {@code Retry-After} header value, or {@code null}
     */
    public static DeliveryOutcome fromStatus(int status, long latencyMs, String retryAfter) {
        if (status >= 200 && status < 300) {
            return new DeliveryOutcome.Success(status, latencyMs);
        }
        // 408 and 429 mean "try later"; 5xx means the receiver is broken right now.
        if (status == 408 || status == 429 || status >= 500) {
            return new DeliveryOutcome.Retryable(status, "HTTP " + status, parseRetryAfter(retryAfter));
        }
        if (status >= 300 && status < 400) {
            return new DeliveryOutcome.Permanent(status, "redirect not followed (HTTP " + status + ")");
        }
        // Remaining 4xx (400, 401, 403, 404, 410, ...) and anything unexpected such as 1xx.
        return new DeliveryOutcome.Permanent(status, "HTTP " + status);
    }

    /** Classifies a failure where no response arrived. */
    public static DeliveryOutcome fromException(Throwable error) {
        // A bad URL or header value will fail the same way every time.
        if (error instanceof IllegalArgumentException) {
            return new DeliveryOutcome.Permanent(0, "invalid request: " + error.getMessage());
        }
        // Timeouts, refused connections, TLS and other I/O errors are usually temporary on the receiver side.
        if (error instanceof IOException) {
            return new DeliveryOutcome.Retryable(null, error.getClass().getSimpleName(), null);
        }
        return new DeliveryOutcome.Retryable(null, "unexpected " + error.getClass().getSimpleName(), null);
    }

    /** Reads {@code Retry-After} given in whole seconds. The HTTP-date form is ignored and gives {@code null}. */
    static Duration parseRetryAfter(String value) {
        if (value == null) {
            return null;
        }
        try {
            long seconds = Long.parseLong(value.trim());
            return seconds < 0 ? null : Duration.ofSeconds(seconds);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
