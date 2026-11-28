package com.pulseguard.backend.dto.request;

import jakarta.validation.constraints.*;

import java.util.List;

public record UpdateEndpointRequest(
        @Size(max = 2048)
        @Pattern(regexp = "^https?://.+", message = "must start with http:// or https://")
        String url,

        @Size(min = 1, max = 50, message = "between 1 and 50 event types")
        List<@NotBlank @Size(max = 100) String> eventTypes,

        @Min(1) @Max(1000)
        Integer maxConcurrency
) {}