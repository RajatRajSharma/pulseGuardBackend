package com.pulseguard.backend.port;

import com.pulseguard.backend.delivery.DeliveryMessage;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Puts a message on a retry topic or on the dead-letter topic. */
public interface RetryPublisher {

    /** Completes when the broker has safely stored the message; completes with an error if it could not. */
    CompletableFuture<Void> publishTo(String topic, DeliveryMessage message);

    /** Sends text exactly as it was received (for messages that cannot be read), with extra header values. */
    CompletableFuture<Void> publishRaw(String topic, String key, String value, Map<String, String> headers);
}
