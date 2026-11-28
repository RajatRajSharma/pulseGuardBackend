package com.pulseguard.backend.dto.response;

import java.util.UUID;

/** duplicate = true when the same Idempotency-Key was already accepted. */
public record EventAccepted(
        UUID eventId,
        boolean duplicate
) {}
