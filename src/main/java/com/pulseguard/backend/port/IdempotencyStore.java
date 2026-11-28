package com.pulseguard.backend.port;

import java.util.UUID;

/**
 * Makes "send the same event twice" safe. A key's life:
 * <pre>
 *   begin()  -> Fresh        process the event
 *                 |-- success -> complete(eventId)   later begin() -> Duplicate(eventId)
 *                 |-- failure -> abandon()           later begin() -> Fresh (the client may retry)
 *   begin()  -> InProgress   another request holds the key right now
 * </pre>
 * Keys are scoped by tenant, so two tenants can use the same key text without colliding.
 */
public interface IdempotencyStore {

    IdempotencyResult begin(UUID tenantId, String key);

    void complete(UUID tenantId, String key, UUID eventId);

    void abandon(UUID tenantId, String key);
}
