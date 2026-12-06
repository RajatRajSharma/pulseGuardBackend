package com.pulseguard.backend.port;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.entity.Endpoint;

import java.util.Map;

/** Sends one delivery to an endpoint and reports what happened. */
public interface WebhookSender {

    /**
     * Blocks until the receiver answers or a timeout hits. Never throws: every failure becomes a {@link DeliveryOutcome}.
     *
     * @param extraHeaders headers added to the request on top of the standard ones (a decorator uses this to add the signature)
     */
    DeliveryOutcome send(DeliveryMessage message, Endpoint endpoint, Map<String, String> extraHeaders);

    /** Sends with no extra headers. */
    default DeliveryOutcome send(DeliveryMessage message, Endpoint endpoint) {
        return send(message, endpoint, Map.of());
    }
}
