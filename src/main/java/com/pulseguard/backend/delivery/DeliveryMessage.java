package com.pulseguard.backend.delivery;

import com.pulseguard.backend.util.Uuids;

import java.time.Instant;
import java.util.UUID;

/**
 * One "deliver this event to this endpoint" job. This is the JSON that travels through Kafka.
 *
 * @param schemaVersion version of this layout; increase it when the fields change in a breaking way
 * @param eventId       the event the sender app gave us
 * @param deliveryId    this one event-to-endpoint delivery
 * @param endpointId    where to deliver (also the Kafka key)
 * @param payloadJson   the event body as raw JSON text. It is never parsed and re-written on the way,
 *                      so the bytes we sign later are the bytes we send
 * @param attempt       1 for the first try, +1 for every retry
 * @param createdAt     when the event was accepted (used to measure delivery lag)
 * @param notBefore     do not deliver before this time (used by retries)
 * @param traceId       one id that follows the event through the logs
 */
public record DeliveryMessage(
        int schemaVersion,
        UUID eventId,
        UUID deliveryId,
        UUID endpointId,
        UUID tenantId,
        String eventType,
        String payloadJson,
        int attempt,
        Instant createdAt,
        Instant notBefore,
        String traceId
) {
    public static final int CURRENT_SCHEMA_VERSION = 1;

    /** The first delivery attempt of an event to one endpoint. */
    public static DeliveryMessage firstAttempt(UUID eventId, UUID endpointId, UUID tenantId,
                                               String eventType, String payloadJson, Instant now) {
        return new DeliveryMessage(CURRENT_SCHEMA_VERSION, eventId, Uuids.v7(), endpointId, tenantId,
                eventType, payloadJson, 1, now, now, eventId.toString());   // one trace per event
    }

    /** The same job, same attempt number, to be tried later. Used when the attempt did not happen. */
    public DeliveryMessage deferred(Instant notBefore) {
        return new DeliveryMessage(schemaVersion, eventId, deliveryId, endpointId, tenantId, eventType,
                payloadJson, attempt, createdAt, notBefore, traceId);
    }

    /** The same job for the next try. Keeps the delivery id, so all attempts belong to one delivery. */
    public DeliveryMessage nextAttempt(Instant notBefore) {
        return new DeliveryMessage(schemaVersion, eventId, deliveryId, endpointId, tenantId, eventType,
                payloadJson, attempt + 1, createdAt, notBefore, traceId);
    }
}
