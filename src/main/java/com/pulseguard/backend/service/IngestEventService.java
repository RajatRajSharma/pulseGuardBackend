package com.pulseguard.backend.service;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.dto.request.EventRequest;
import com.pulseguard.backend.dto.response.EventAccepted;
import com.pulseguard.backend.exception.BadRequestException;
import com.pulseguard.backend.exception.ConflictException;
import com.pulseguard.backend.exception.RateLimitedException;
import com.pulseguard.backend.exception.ServiceUnavailableException;
import com.pulseguard.backend.port.EventPublisher;
import com.pulseguard.backend.port.IdempotencyResult;
import com.pulseguard.backend.port.IdempotencyStore;
import com.pulseguard.backend.port.RateLimitDecision;
import com.pulseguard.backend.port.RateLimiter;
import com.pulseguard.backend.security.AuthContext;
import com.pulseguard.backend.util.Uuids;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** The whole "accept an event" flow: rate limit, duplicate check, then hand one job per endpoint to Kafka. */
@Slf4j
@Service
@RequiredArgsConstructor
public class IngestEventService {

    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;
    private static final Duration PUBLISH_TIMEOUT = Duration.ofSeconds(5);   // longer than the Kafka producer's own limit

    private final RateLimiter rateLimiter;
    private final IdempotencyStore idempotency;
    private final EndpointMatcher endpoints;
    private final EventPublisher publisher;

    public IngestResult ingest(AuthContext auth, EventRequest request, String idempotencyKey) {
        // Step 0: a bad key is rejected before it costs any rate limit budget.
        String idemKey = cleanIdempotencyKey(idempotencyKey);

        // Step 1: rate limit. Over the limit -> 429. A throttled request costs the least.
        RateLimitDecision limit = rateLimiter.tryAcquire(auth.tenantId(), auth.ratePerMinute(), RATE_LIMIT_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitedException(limit.retryAfter());
        }

        // Step 2: duplicate check (only when the client sent an Idempotency-Key).
        //         Duplicate -> answer with the original event id. InProgress -> 409. Fresh -> carry on.
        if (idemKey != null) {
            IdempotencyResult claim = beginIdempotency(auth.tenantId(), idemKey);
            if (claim instanceof IdempotencyResult.Duplicate duplicate) {
                return new IngestResult(new EventAccepted(duplicate.originalEventId(), true), limit.remaining());
            }
            if (claim instanceof IdempotencyResult.InProgress) {
                throw new ConflictException("A request with this Idempotency-Key is still being processed");
            }
        }

        // Step 3: we own the key now. Create the event and hand it to Kafka.
        UUID eventId = Uuids.v7();
        try {
            publishToMatchingEndpoints(auth.tenantId(), eventId, request);
        } catch (RuntimeException e) {
            // Step 4a: it failed. Free the key, or the client's retry would be treated as a duplicate
            //          and the event would be lost for good.
            if (idemKey != null) {
                abandonIdempotency(auth.tenantId(), idemKey);
            }
            throw e;
        }

        // Step 4b: it worked. Remember the result so a retry gets the same event id back.
        if (idemKey != null) {
            completeIdempotency(auth.tenantId(), idemKey, eventId);
        }
        return new IngestResult(new EventAccepted(eventId, false), limit.remaining());
    }

    // ---------- fan-out ----------

    private void publishToMatchingEndpoints(UUID tenantId, UUID eventId, EventRequest request) {
        // One job per ACTIVE endpoint that subscribed to this event type. No match = nothing to deliver.
        List<UUID> endpointIds = endpoints.matching(tenantId, request.type());
        if (endpointIds.isEmpty()) {
            return;
        }

        // The payload becomes text once, here. From now on it travels as a string and is never parsed again.
        String payloadJson = request.payload().toString();
        Instant now = Instant.now();

        List<CompletableFuture<Void>> acks = endpointIds.stream()
                .map(endpointId -> publisher.publish(
                        DeliveryMessage.firstAttempt(eventId, endpointId, tenantId, request.type(), payloadJson, now)))
                .toList();

        awaitAll(acks);
    }

    /** Waits until Kafka has acknowledged every message. If any fails (or it takes too long) -> 503. */
    private void awaitAll(List<CompletableFuture<Void>> acks) {
        try {
            CompletableFuture.allOf(acks.toArray(new CompletableFuture[0]))
                    .get(PUBLISH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServiceUnavailableException("The event could not be stored, please retry", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new ServiceUnavailableException("The event could not be stored, please retry", e);
        }
    }

    // ---------- idempotency helpers ----------

    private String cleanIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new BadRequestException("Idempotency-Key must be at most " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return key;
    }

    private IdempotencyResult beginIdempotency(UUID tenantId, String key) {
        try {
            return idempotency.begin(tenantId, key);
        } catch (RuntimeException e) {
            // Redis is down: we cannot tell whether this is a duplicate, so we do not guess. The client retries.
            throw new ServiceUnavailableException("Duplicate check is unavailable, please retry", e);
        }
    }

    private void completeIdempotency(UUID tenantId, String key, UUID eventId) {
        try {
            idempotency.complete(tenantId, key, eventId);
        } catch (RuntimeException e) {
            // The event is already in Kafka, so the client still gets its 202. The key stays "in progress" until it expires.
            log.warn("Could not mark idempotency key as done for event {}", eventId, e);
        }
    }

    private void abandonIdempotency(UUID tenantId, String key) {
        try {
            idempotency.abandon(tenantId, key);
        } catch (RuntimeException e) {
            // Never hide the original failure with this one. The key expires on its own.
            log.warn("Could not release idempotency key after a failed publish", e);
        }
    }
}
