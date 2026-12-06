package com.pulseguard.backend.dto.response;

import java.util.UUID;

/**
 * @param replayOf   the failed delivery that was replayed
 * @param deliveryId the new delivery; follow it to see how the replay goes
 */
public record ReplayResponse(UUID replayOf, UUID deliveryId) {}
