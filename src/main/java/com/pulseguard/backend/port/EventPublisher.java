package com.pulseguard.backend.port;

import com.pulseguard.backend.delivery.DeliveryMessage;

import java.util.concurrent.CompletableFuture;

/** Hands a delivery job to the message queue. */
public interface EventPublisher {

    /** Completes when the broker has safely stored the message; completes with an error if it could not. */
    CompletableFuture<Void> publish(DeliveryMessage message);
}
