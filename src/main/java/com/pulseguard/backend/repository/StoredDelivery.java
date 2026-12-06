package com.pulseguard.backend.repository;

import com.pulseguard.backend.delivery.DeliveryStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * A delivery row as it is stored.
 *
 * @param createdAt  part of the primary key (the table is partitioned by it)
 * @param replayedAt when this delivery was replayed, or null
 */
public record StoredDelivery(UUID id, UUID eventId, UUID endpointId, UUID tenantId, String eventType, String payload,
                             DeliveryStatus status, Instant createdAt, Instant replayedAt) {}
