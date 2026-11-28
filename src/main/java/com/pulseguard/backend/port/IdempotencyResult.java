package com.pulseguard.backend.port;

import java.util.UUID;

/** What {@link IdempotencyStore#begin} found for an Idempotency-Key. */
public sealed interface IdempotencyResult {

    /** First time we see this key: the caller now owns it and must process the event. */
    record Fresh() implements IdempotencyResult {}

    /** Another request with the same key is still being processed (answer 409). */
    record InProgress() implements IdempotencyResult {}

    /** This key was already processed: return the original event id instead of creating a new event (answer 200). */
    record Duplicate(UUID originalEventId) implements IdempotencyResult {}
}
