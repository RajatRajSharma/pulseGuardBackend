package com.pulseguard.backend.service;

import com.pulseguard.backend.dto.request.CreateEndpointRequest;
import com.pulseguard.backend.dto.request.UpdateEndpointRequest;
import com.pulseguard.backend.dto.response.EndpointResponse;
import com.pulseguard.backend.dto.response.PageResponse;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.exception.NotFoundException;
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
