package com.pulseguard.backend.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pulseguard.backend.entity.ApiKey;

import java.time.Instant;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiKeyResponse (
        UUID id,
        String name,
        String prefix,
        boolean active,
        Instant createdAt,
        Instant lastUsedAt,
        String key
) {
    public static ApiKeyResponse from(ApiKey apiKey) {
        return from(apiKey, null);
    }
    public static ApiKeyResponse from(ApiKey apiKey, String key) {
        return new ApiKeyResponse(apiKey.getId(), apiKey.getName(), apiKey.getPrefix(),
                apiKey.isActive(), apiKey.getCreatedAt(), apiKey.getLastUsedAt(), key);
    }
}
