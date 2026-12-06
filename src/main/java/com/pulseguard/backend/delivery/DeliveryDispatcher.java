package com.pulseguard.backend.delivery;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.port.BreakerPermit;
import com.pulseguard.backend.port.BreakerState;
import com.pulseguard.backend.port.BreakerStore;
import com.pulseguard.backend.port.RetryPublisher;
import com.pulseguard.backend.service.AlertService;
import com.pulseguard.backend.port.WebhookSender;
import com.pulseguard.backend.repository.DeliveryRepository;
import com.pulseguard.backend.repository.EndpointRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * Delivers messages concurrently, one virtual thread per message.
 *
 * A virtual thread is cheap and does not hold an OS thread while it waits for the receiver, so thousands
 * can wait on slow endpoints at once. That also means nothing limits them by default, so two limits are set here:
 * <ul>
 *   <li>per endpoint ({@code Endpoint.maxConcurrency}): a slow or small receiver cannot be flooded, and its
 *       waiting messages do not use up the permits that healthy endpoints need (bulkhead);</li>
 *   <li>global: caps open sockets and memory for our own process.</li>
 * </ul>
 */
@Component
public class DeliveryDispatcher {

    /** The permits of one endpoint, with the limit they were created for (to notice a changed limit). */
    private record Gate(int limit, Semaphore permits) {}

    private static final Logger log = LoggerFactory.getLogger(DeliveryDispatcher.class);

    private final EndpointRepository endpoints;
    private final WebhookSender sender;
    private final DeliveryRepository deliveries;
    private final RetryPolicy retryPolicy;
    private final RetryPublisher retryPublisher;
    private final BreakerStore breaker;
    private final AlertService alerts;
    private final Semaphore global;
    // One virtual thread per task. Virtual threads are not pooled: creating one costs about as much as creating an object.
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<UUID, Gate> gates = new ConcurrentHashMap<>();

    public DeliveryDispatcher(EndpointRepository endpoints, WebhookSender sender, DeliveryRepository deliveries,
                              RetryPolicy retryPolicy, RetryPublisher retryPublisher, BreakerStore breaker, AlertService alerts,
                              @Value("${pulseguard.delivery.max-in-flight:5000}") int maxInFlight) {
        this.endpoints = endpoints;
        this.sender = sender;
        this.deliveries = deliveries;
        this.retryPolicy = retryPolicy;
        this.retryPublisher = retryPublisher;
        this.breaker = breaker;
        this.alerts = alerts;
        this.global = new Semaphore(maxInFlight, true);
    }

    /**
     * Starts the delivery on a virtual thread and returns at once.
     * The future completes after the result is saved, or fails if anything threw (for example the database was down).
     */
    public CompletableFuture<Void> dispatch(DeliveryMessage message) {
        return CompletableFuture.runAsync(() -> process(message), executor);
    }

    private void process(DeliveryMessage message) {
        Optional<DeliveryOutcome> result = deliver(message);
        if (result.isEmpty()) {
            // The circuit breaker refused the call. No attempt happened, so none is recorded or counted:
            // the same attempt is parked on a retry topic until the endpoint may be tried again.
            RetryDecision parked = retryPolicy.defer();
            retryPublisher.publishTo(parked.topic(), message.deferred(parked.notBefore())).join();
            return;
        }
        DeliveryOutcome outcome = result.get();

        if (outcome instanceof DeliveryOutcome.Retryable retryable) {
            Optional<RetryDecision> decision = retryPolicy.next(message.attempt(), retryable);
            if (decision.isPresent()) {
                // Save the failed attempt first, then queue the retry. If queueing fails, the future fails and the whole
                // message is tried again later: the receiver may get it twice, but the retry is never lost.
                deliveries.record(message, outcome);
                RetryDecision next = decision.get();
                retryPublisher.publishTo(next.topic(), message.nextAttempt(next.notBefore())).join();
                return;
            }
            // No attempts left: the delivery ends as failed for good, like a permanent failure.
            int status = retryable.status() == null ? 0 : retryable.status();
            outcome = new DeliveryOutcome.Permanent(status,
                    "retries exhausted after " + message.attempt() + " attempts: " + retryable.reason());
        }

        deliveries.record(message, outcome);
        if (outcome instanceof DeliveryOutcome.Permanent) {
            // Same order as for a retry: saved first, then queued. The dead-letter topic is where a replay starts from.
            retryPublisher.publishTo(KafkaTopicConfig.DLQ, message).join();
            String reason = ((DeliveryOutcome.Permanent) outcome).reason();
            tryToAlert(() -> alerts.deliveryDeadLettered(message.tenantId(), message.endpointId(), message.deliveryId(), reason));
        }
    }

    /** Returns the result of the attempt, or empty when the circuit breaker did not allow the call. */
    private Optional<DeliveryOutcome> deliver(DeliveryMessage message) {
        Endpoint endpoint = endpoints.findById(message.endpointId()).orElse(null);
        if (endpoint == null) {
            return Optional.of(new DeliveryOutcome.Permanent(0, "endpoint not found"));
        }
        if (endpoint.getState() == EndpointState.DISABLED) {
            return Optional.of(new DeliveryOutcome.Permanent(0, "endpoint disabled"));
        }
        // Asked before waiting for permits: a message for a failing endpoint should not queue behind others to be refused.
        if (breaker.tryAcquire(endpoint.getId()) == BreakerPermit.REJECT) {
            return Optional.empty();
        }

        Semaphore endpointPermits = gateFor(endpoint);
        // Order matters: endpoint first, then global. Taking a global permit first would let messages waiting
        // for a busy endpoint hold global permits and starve every healthy endpoint.
        endpointPermits.acquireUninterruptibly();
        try {
            global.acquireUninterruptibly();
            try {
                DeliveryOutcome outcome = send(message, endpoint);
                reportToBreaker(endpoint, outcome);
                return Optional.of(outcome);
            } finally {
                global.release();
            }
        } finally {
            endpointPermits.release();
        }
    }

    /** An exception from the sender counts as a failure too; otherwise a probe that crashed would never report back. */
    private DeliveryOutcome send(DeliveryMessage message, Endpoint endpoint) {
        try {
            return sender.send(message, endpoint);
        } catch (RuntimeException e) {
            breaker.recordFailure(endpoint.getId());
            throw e;
        }
    }

    /**
     * The breaker measures whether the endpoint is reachable and healthy. A permanent failure (for example 404 or 400)
     * means the receiver answered, so it is not a sign of an unhealthy endpoint.
     */
    private void reportToBreaker(Endpoint endpoint, DeliveryOutcome outcome) {
        if (outcome instanceof DeliveryOutcome.Retryable) {
            if (breaker.recordFailure(endpoint.getId()) == BreakerState.OPEN
                    && changeState(endpoint, EndpointState.ACTIVE, EndpointState.PAUSED_BY_BREAKER)) {
                tryToAlert(() -> alerts.endpointPaused(endpoint.getTenantId(), endpoint.getId()));   // only the call that really paused it
            }
        } else if (breaker.recordSuccess(endpoint.getId()) == BreakerState.CLOSED) {
            changeState(endpoint, EndpointState.PAUSED_BY_BREAKER, EndpointState.ACTIVE);
        }
    }

    /**
     * Shows the breaker's state on the endpoint. It only changes ACTIVE and PAUSED_BY_BREAKER into each other: the
     * update is conditional, so an endpoint that a person disabled is never switched back on by a probe.
     * Failing to save it must not fail the delivery: the call is already made, and the breaker itself still works.
     */
    private boolean changeState(Endpoint endpoint, EndpointState from, EndpointState to) {
        if (endpoint.getState() != from) {
            return false;
        }
        try {
            return endpoints.transition(endpoint.getId(), from, to) > 0;
        } catch (RuntimeException e) {
            log.warn("Could not change endpoint {} from {} to {}: {}", endpoint.getId(), from, to, e.toString());
            return false;
        }
    }

    /** An alert that cannot be raised must never fail or repeat a delivery that is already done. */
    private void tryToAlert(Runnable alert) {
        try {
            alert.run();
        } catch (RuntimeException e) {
            log.warn("Could not raise an alert: {}", e.toString());
        }
    }

    /**
     * The permits of this endpoint. If its {@code maxConcurrency} was changed, a new set is used from then on;
     * calls that already hold a permit release the old set, which they still reference.
     * Entries stay until restart: one small object per endpoint that received traffic.
     */
    private Semaphore gateFor(Endpoint endpoint) {
        int limit = endpoint.getMaxConcurrency();
        // compute() runs atomically per key, so two threads cannot create two different sets for the same endpoint.
        return gates.compute(endpoint.getId(), (id, current) ->
                current != null && current.limit() == limit ? current : new Gate(limit, new Semaphore(limit, true))
        ).permits();
    }

    @PreDestroy
    public void shutdown() {
        executor.close();   // waits for running deliveries to finish
    }
}
