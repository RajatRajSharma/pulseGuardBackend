package com.pulseguard.backend.dto.request;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * @param email must be set when {@code enabled} is true
 */
public record UpdateAlertSettingsRequest(

        @NotNull
        Boolean enabled,

        @Email @Size(max = 254)
        String email,

        Boolean onDeadLetter,

        Boolean onEndpointPaused
) {}
