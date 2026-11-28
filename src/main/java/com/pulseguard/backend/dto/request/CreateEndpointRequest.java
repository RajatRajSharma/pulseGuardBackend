package com.pulseguard.backend.dto.request;

import jakarta.validation.constraints.*;

import java.util.List;

public record CreateEndpointRequest(

        @NotBlank
        @Size(max = 2048)
        @Pattern(regexp = "^https?://.+", message = "must start with http:// or https://")
        String url,

        @NotEmpty(message = "at least one event type is required")
        @Size(max = 50, message = "at most 50 event types")
        List<@NotBlank @Size(max = 100) String> eventTypes,

        @Min(1) @Max(1000)
        Integer maxConcurrency
) {}
