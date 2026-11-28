package com.pulseguard.backend.security;

import java.util.UUID;

public record AuthContext (
    UUID tenantId,
    UUID apiKeyId,
    int ratePerMinute   // the tenant's limit for events per minute
) {}
