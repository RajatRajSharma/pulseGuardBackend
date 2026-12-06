package com.pulseguard.backend.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.repository.EndpointRepository;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * "Which endpoints of this tenant want this event type?" This runs for every event, so the answer is cached.
 * The cache holds each tenant's endpoints that accept events (ACTIVE, and PAUSED_BY_BREAKER, whose events wait for it
 * to recover) for 30 s and is cleared whenever an endpoint changes.
 */
@Component
public class EndpointMatcher {

    static final Duration TTL = Duration.ofSeconds(30);
    private static final int MAX_TENANTS = 10_000;

    /** Only what matching needs, not the whole entity. */
    record ActiveEndpoint(UUID id, Set<String> eventTypes) {}

    private final EndpointRepository endpointRepository;

    private final Cache<UUID, List<ActiveEndpoint>> activeByTenant = Caffeine.newBuilder()
            .expireAfterWrite(TTL)
            .maximumSize(MAX_TENANTS)
            .build();

    public EndpointMatcher(EndpointRepository endpointRepository) {
        this.endpointRepository = endpointRepository;
    }

    public List<UUID> matching(UUID tenantId, String eventType) {
        // Step 1: the tenant's active endpoints. A cache miss reads the database once; an empty list is cached too.
        List<ActiveEndpoint> active = activeByTenant.get(tenantId, this::load);

        // Step 2: keep the endpoints subscribed to this exact event type.
        return active.stream()
                .filter(endpoint -> endpoint.eventTypes().contains(eventType))
                .map(ActiveEndpoint::id)
                .toList();
    }

    /** Call after an endpoint of this tenant is created, changed or deleted. */
    public void invalidate(UUID tenantId) {
        activeByTenant.invalidate(tenantId);
    }

    private List<ActiveEndpoint> load(UUID tenantId) {
        return endpointRepository.findAllByTenantIdAndStateIn(tenantId, EndpointState.ACCEPTING_EVENTS).stream()
                .map(endpoint -> new ActiveEndpoint(endpoint.getId(), Set.copyOf(endpoint.getEventTypes())))
                .toList();
    }
}
