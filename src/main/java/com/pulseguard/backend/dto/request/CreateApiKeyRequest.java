package com.pulseguard.backend.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateApiKeyRequest (
    @NotBlank
    @Size(max = 100)
    String name
) {}
