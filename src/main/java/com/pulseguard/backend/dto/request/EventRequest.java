package com.pulseguard.backend.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

/** Body of POST /api/v1/events: { "type": "payment.succeeded", "payload": { ...any JSON... } }. */
public record EventRequest(

        @NotBlank
        @Size(max = 100)
        String type,

        @NotNull(message = "must not be null")
        JsonNode payload
) {}
