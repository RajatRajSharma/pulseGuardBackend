package com.pulseguard.backend.service;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryStatus;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.exception.ConflictException;
import com.pulseguard.backend.exception.NotFoundException;
import com.pulseguard.backend.exception.ServiceUnavailableException;
import com.pulseguard.backend.port.EventPublisher;
import com.pulseguard.backend.repository.EndpointRepository;
import com.pulseguard.backend.repository.ReplayRepository;
import com.pulseguard.backend.repository.StoredDelivery;
import com.pulseguard.backend.util.Uuids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Sends a delivery that failed for good (DLQ) again, from the first attempt.
 *
 * A replay creates a NEW delivery with a new id. The failed one is left as it was, so the history is never
 * rewritten, and the audit table records who replayed what. Every lookup includes the tenant: knowing a
 * delivery id is not enough to touch someone else's delivery (IDOR).
 */
@Service
public class ReplayService {

    /** The new delivery that a replay created. */
    public record Replayed(UUID replayOf, UUID deliveryId) {}

    /** The outcome of a bulk replay. {@code more} is true when the limit was reached and failed deliveries may remain. */
    public record BulkResult(UUID bulkId, int replayed, int failed, boolean more) {}

    public static final int MAX_BULK = 1000;
    private static final Logger log = LoggerFactory.getLogger(ReplayService.class);
    private static final long PUBLISH_TIMEOUT_SECONDS = 10;

    private final ReplayRepository replays;
    private final EndpointRepository endpoints;
    private final EventPublisher publisher;
    private final Clock clock;

    public ReplayService(ReplayRepository replays, EndpointRepository endpoints, EventPublisher publisher, Clock clock) {
        this.replays = replays;
        this.endpoints = endpoints;
        this.publisher = publisher;
        this.clock = clock;
    }

    /**
     * Replays one delivery.
     *
     * @param requestedBy    who asked (the API key id), for the audit row
     * @param idempotencyKey optional. Repeating a request with the same key returns the first result and sends nothing new
     */
    public Replayed replay(UUID tenantId, String requestedBy, UUID deliveryId, String idempotencyKey) {
        if (idempotencyKey != null) {
            var done = replays.findByIdempotencyKey(tenantId, idempotencyKey);
            if (done.isPresent()) {
                return sameRequest(done.get(), deliveryId);
            }
        }

        StoredDelivery original = replays.findOwned(tenantId, deliveryId)
                .orElseThrow(() -> new NotFoundException("Delivery not found"));   // another tenant's id looks the same
        requireReplayable(original);
        requireUsableEndpoint(tenantId, original.endpointId());

        try {
            return replayOne(original, requestedBy, idempotencyKey, null);
        } catch (DuplicateKeyException e) {
            // Two requests with the same key arrived together; the other one won.
            return replays.findByIdempotencyKey(tenantId, idempotencyKey)
                    .map(done -> sameRequest(done, deliveryId))
                    .orElseThrow(() -> e);
        }
    }

    /**
     * Replays the oldest failed-for-good deliveries of one endpoint that were not replayed yet.
     * Call it again for the rest while {@code more} is true.
     */
    public BulkResult replayAll(UUID tenantId, String requestedBy, UUID endpointId, int limit) {
        int size = Math.min(Math.max(limit, 1), MAX_BULK);
        requireUsableEndpoint(tenantId, endpointId);

        UUID bulkId = Uuids.v7();
        List<StoredDelivery> candidates = replays.findReplayable(tenantId, endpointId, size);
        int replayed = 0;
        int failed = 0;
        for (StoredDelivery original : candidates) {
            try {
                replayOne(original, requestedBy, null, bulkId);
                replayed++;
            } catch (ServiceUnavailableException e) {
                // The queue is not reachable. Trying the rest would fail the same way, so stop here.
                failed = candidates.size() - replayed;
                break;
            }
        }
        log.info("Bulk replay {} of endpoint {} for tenant {}: {} replayed, {} failed", bulkId, endpointId, tenantId, replayed, failed);
        return new BulkResult(bulkId, replayed, failed, candidates.size() == size);
    }

    private Replayed replayOne(StoredDelivery original, String requestedBy, String idempotencyKey, UUID bulkId) {
        UUID newId = Uuids.v7();
        UUID auditId = Uuids.v7();
        // Microseconds is all Postgres stores. The message carries the same value, so the worker's later write
        // finds this row and updates it, instead of creating a second one.
        var createdAt = clock.instant().truncatedTo(ChronoUnit.MICROS);

        // Save first, then queue. The row exists before any worker can touch the message.
        replays.insertReplay(original, newId, createdAt, auditId, requestedBy, idempotencyKey, bulkId);

        DeliveryMessage message = new DeliveryMessage(DeliveryMessage.CURRENT_SCHEMA_VERSION, original.eventId(), newId,
                original.endpointId(), original.tenantId(), original.eventType(), original.payload(), 1,
                createdAt, createdAt, original.eventId().toString());
        try {
            publisher.publish(message).get(PUBLISH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            replays.undoReplay(original, newId, createdAt, auditId);
            throw new ServiceUnavailableException("Could not queue the replay, try again", e);
        } catch (Exception e) {
            // Nothing is queued, so no PENDING delivery may stay behind. (If the broker did store it but the answer
            // was lost, the worker writes the delivery row again when it processes the message.)
            replays.undoReplay(original, newId, createdAt, auditId);
            throw new ServiceUnavailableException("Could not queue the replay, try again", e);
        }
        return new Replayed(original.id(), newId);
    }

    /** The same key must mean the same request. A key reused for a different delivery is a client mistake. */
    private static Replayed sameRequest(ReplayRepository.DoneReplay done, UUID requestedDeliveryId) {
        if (!done.originalDeliveryId().equals(requestedDeliveryId)) {
            throw new ConflictException("This Idempotency-Key was already used for a different delivery");
        }
        return new Replayed(done.originalDeliveryId(), done.newDeliveryId());
    }

    private static void requireReplayable(StoredDelivery delivery) {
        if (delivery.status() != DeliveryStatus.DLQ) {
            throw new ConflictException("Only a delivery that failed for good (status DLQ) can be replayed");
        }
    }

    private Endpoint requireUsableEndpoint(UUID tenantId, UUID endpointId) {
        Endpoint endpoint = endpoints.findByIdAndTenantId(endpointId, tenantId)
                .orElseThrow(() -> new ConflictException("The endpoint of this delivery no longer exists"));
        if (endpoint.getState() == EndpointState.DISABLED) {
            // It would be refused and dead-lettered again.
            throw new ConflictException("The endpoint is disabled; enable it first");
        }
        return endpoint;
    }
}
