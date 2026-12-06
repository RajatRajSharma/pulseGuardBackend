package com.pulseguard.backend.delivery;

import java.util.Optional;

/** Decides what happens after a retryable failure. Different schedules can be swapped in without touching the dispatcher. */
public interface RetryPolicy {

    /**
     * @param attemptJustFailed 1 for the first try, 2 for the second, and so on
     * @param cause             why the attempt failed
     * @return where and when to try again, or empty when the attempts are used up
     */
    Optional<RetryDecision> next(int attemptJustFailed, DeliveryOutcome.Retryable cause);

    /** Where to park a message that was not tried at all (the circuit breaker refused), without using up an attempt. */
    RetryDecision defer();
}
