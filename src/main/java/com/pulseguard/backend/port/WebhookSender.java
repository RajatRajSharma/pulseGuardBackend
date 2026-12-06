package com.pulseguard.backend.port;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.entity.Endpoint;

/** Sends one delivery to an endpoint and reports what happened. */
public interface WebhookSender {

    /** Blocks until the receiver answers or a timeout hits. Never throws: every failure becomes a {@link DeliveryOutcome}. */
    DeliveryOutcome send(DeliveryMessage message, Endpoint endpoint);
}
