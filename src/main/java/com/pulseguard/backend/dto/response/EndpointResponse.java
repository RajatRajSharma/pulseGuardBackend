package com.pulseguard.backend.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL) // removes field if it's null
public record EndpointResponse(
        UUID id,
        String url,
        List<String> eventTypes,
        EndpointState state,
        int maxConcurrency,
        Instant createdAt,
        String secret   // only to show on create, shown once
) {
    public  static EndpointResponse from(Endpoint e) {
        return from(e, null);
    }
    public static EndpointResponse from(Endpoint e, String secret) {
        return new EndpointResponse(e.getId(), e.getUrl(), e.getEventTypes(),
                e.getState(), e.getMaxConcurrency(), e.getCreatedAt(), secret);
    }
}
