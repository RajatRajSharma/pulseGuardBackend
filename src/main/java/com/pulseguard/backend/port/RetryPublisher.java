package com.pulseguard.backend.port;

import com.pulseguard.backend.delivery.DeliveryMessage;

import java.util.concurrent.CompletableFuture;

/** Puts a delivery job on one of the retry topics. */
public interface RetryPublisher {

    /** Completes when the broker has safely stored the message; completes with an error if it could not. */
    CompletableFuture<Void> publishTo(String topic, DeliveryMessage message);
}
