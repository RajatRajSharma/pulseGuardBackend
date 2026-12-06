package com.pulseguard.backend.service;

import com.pulseguard.backend.dto.request.CreateEndpointRequest;
import com.pulseguard.backend.dto.request.UpdateEndpointRequest;
import com.pulseguard.backend.dto.response.EndpointResponse;
import com.pulseguard.backend.dto.response.PageResponse;
import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.dto.response.TestDeliveryResponse;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.exception.NotFoundException;
import com.pulseguard.backend.port.BreakerStore;
import com.pulseguard.backend.port.WebhookSender;
import com.pulseguard.backend.repository.EndpointRepository;
import com.pulseguard.backend.repository.TenantRepository;
import com.pulseguard.backend.security.SecretCipher;
import com.pulseguard.backend.util.AfterCommit;
import com.pulseguard.backend.util.EndpointCursor;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class EndpointService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_PAGE_SIZE = 100;

    private final EndpointRepository endpointRepository;
    private final TenantRepository tenantRepository;
    private final SecretCipher secretCipher;
    private final EndpointMatcher endpointMatcher;
    private final WebhookSender sender;
    private final BreakerStore breaker;

    @Transactional(readOnly = true)
    public PageResponse<EndpointResponse> list(UUID tenantId, int limit, String cursor) {
        int size = Math.min(Math.max(limit, 1), MAX_PAGE_SIZE);
        Pageable pageable = PageRequest.of(0, size + 1);   // ask for ONE EXTRA row to learn if a next page exists

        List<Endpoint> rows;
        if (cursor == null || cursor.isBlank()) {
            rows = endpointRepository.findByTenantIdOrderByCreatedAtDescIdDesc(tenantId, pageable);
        } else {
            EndpointCursor after = EndpointCursor.decode(cursor);
            rows = endpointRepository.findPageAfter(tenantId, after.createdAt(), after.id(), pageable);
        }

        boolean hasMore = rows.size() > size;
        List<Endpoint> page = hasMore ? rows.subList(0, size) : rows;
        String nextCursor = hasMore ? EndpointCursor.of(page.get(size - 1)).encode() : null;

        return new PageResponse<>(page.stream().map(EndpointResponse::from).toList(), nextCursor);
    }

    @Transactional(readOnly = true)
    public EndpointResponse get(UUID tenantId, UUID id) {
        return EndpointResponse.from(findOwned(tenantId, id));
    }

    @Transactional
    public EndpointResponse update(UUID tenantId, UUID id, UpdateEndpointRequest request) {
        Endpoint endpoint = findOwned(tenantId, id);

        if (request.url() != null) endpoint.setUrl(request.url());

        if (request.eventTypes() != null) endpoint.setEventTypes(request.eventTypes());

        if (request.maxConcurrency() != null) endpoint.setMaxConcurrency(request.maxConcurrency());

        forgetCachedMatches(tenantId);
        return EndpointResponse.from(endpoint);   // saved automatically when the transaction commits
    }

    /** Switches the endpoint on again, from DISABLED or PAUSED_BY_BREAKER, and clears its circuit breaker. */
    @Transactional
    public EndpointResponse enable(UUID tenantId, UUID id) {
        Endpoint endpoint = findOwned(tenantId, id);
        endpoint.setState(EndpointState.ACTIVE);
        forgetCachedMatches(tenantId);
        AfterCommit.run(() -> breaker.reset(id));   // after the commit, so a rolled back change leaves the breaker alone
        return EndpointResponse.from(endpoint);
    }

    /** Switches the endpoint off. Nothing new is queued for it, and what is queued is not sent. */
    @Transactional
    public EndpointResponse disable(UUID tenantId, UUID id) {
        Endpoint endpoint = findOwned(tenantId, id);
        endpoint.setState(EndpointState.DISABLED);
        forgetCachedMatches(tenantId);
        return EndpointResponse.from(endpoint);
    }

    /**
     * Sends one signed test event to the endpoint now and reports what happened. Nothing is saved and the circuit
     * breaker is not told. It is not a transaction on purpose: the database connection must not be held while we wait
     * for a slow receiver.
     */
    public TestDeliveryResponse test(UUID tenantId, UUID id) {
        Endpoint endpoint = findOwned(tenantId, id);
        DeliveryMessage message = DeliveryMessage.firstAttempt(UUID.randomUUID(), endpoint.getId(), tenantId,
                "pulseguard.test", "{\"message\":\"This is a test event from PulseGuard\"}", Instant.now());
        return TestDeliveryResponse.from(sender.send(message, endpoint));
    }

    @Transactional
    public void delete(UUID tenantId, UUID id) {
        endpointRepository.delete(findOwned(tenantId, id));
        forgetCachedMatches(tenantId);
    }

    // The event matching cache must not keep serving the old list of endpoints.
    private void forgetCachedMatches(UUID tenantId) {
        AfterCommit.run(() -> endpointMatcher.invalidate(tenantId));
    }

    private Endpoint findOwned(UUID tenantId, UUID id) {
        return endpointRepository.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> new NotFoundException("Endpoint not found"));
    }

    @Transactional
    public EndpointResponse create(UUID tenantId, CreateEndpointRequest request) {
        if (!tenantRepository.existsById(tenantId)) {
            throw new NotFoundException("Tenant not found");
        }

        String secret = generateSecret();

        Endpoint endpoint = new Endpoint();
        endpoint.setTenantId(tenantId);
        endpoint.setUrl(request.url());
        endpoint.setEventTypes(request.eventTypes());
        endpoint.setSecretEnc(secretCipher.encrypt(secret));
        if (request.maxConcurrency() != null) {
            endpoint.setMaxConcurrency(request.maxConcurrency());
        }

        Endpoint saved = endpointRepository.saveAndFlush(endpoint);
        forgetCachedMatches(tenantId);
        return EndpointResponse.from(saved, secret);
    }

    private String generateSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
