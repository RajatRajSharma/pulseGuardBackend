package com.pulseguard.backend.dto.request;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.util.UUID;

/**
 * @param endpointId the endpoint whose failed deliveries are sent again
 * @param status     optional; only "DLQ" is supported (deliveries that failed for good)
 * @param limit      how many at most in this call (default 500, maximum 1000); repeat the call while {@code more} is true
 */
public record BulkReplayRequest(

        @NotNull
        UUID endpointId,

        @Pattern(regexp = "DLQ", message = "only DLQ is supported")
        String status,

        @Min(1) @Max(1000)
        Integer limit
) {}
