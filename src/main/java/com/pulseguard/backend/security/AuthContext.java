package com.pulseguard.backend.security;

import java.util.UUID;

public record AuthContext (
    UUID tenantId,
    UUID apiKeyId
) {}
