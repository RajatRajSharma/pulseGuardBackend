package com.pulseguard.backend.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pulseguard.backend.delivery.DeliveryOutcome;

/**
 * The result of {@code POST /endpoints/{id}/test}.
 *
 * @param delivered  true when the receiver answered 2xx
 * @param httpStatus the HTTP status, or absent when no response arrived
 * @param latencyMs  how long the receiver took, only when it answered 2xx
 * @param error      why it failed, absent on success
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TestDeliveryResponse(boolean delivered, Integer httpStatus, Long latencyMs, String error) {

    public static TestDeliveryResponse from(DeliveryOutcome outcome) {
        return switch (outcome) {
            case DeliveryOutcome.Success s -> new TestDeliveryResponse(true, s.status(), s.latencyMs(), null);
            case DeliveryOutcome.Retryable r -> new TestDeliveryResponse(false, r.status(), null, r.reason());
            case DeliveryOutcome.Permanent p -> new TestDeliveryResponse(false, p.status() == 0 ? null : p.status(), null, p.reason());
        };
    }
}
