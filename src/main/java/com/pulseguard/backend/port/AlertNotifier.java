package com.pulseguard.backend.port;

import java.util.UUID;

/** Tells a person that something failed. */
public interface AlertNotifier {

    enum Kind {
        /** A delivery failed for good and was dead-lettered. */
        DELIVERY_DEAD_LETTERED,
        /** The circuit breaker opened and the endpoint is paused. */
        ENDPOINT_PAUSED
    }

    /**
     * @param email    where to send it
     * @param message  short text for the person
     * @param deliveryId only for DELIVERY_DEAD_LETTERED
     */
    record Alert(Kind kind, UUID tenantId, UUID endpointId, UUID deliveryId, String email, String message) {}

    void notify(Alert alert);
}
