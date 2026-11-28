package com.pulseguard.backend.service;

import com.pulseguard.backend.dto.request.CreateApiKeyRequest;
import com.pulseguard.backend.dto.response.ApiKeyResponse;
import com.pulseguard.backend.entity.ApiKey;
import com.pulseguard.backend.exception.NotFoundException;
import com.pulseguard.backend.repository.ApiKeyRepository;
import com.pulseguard.backend.repository.TenantRepository;
import com.pulseguard.backend.security.ApiKeyHasher;
import com.pulseguard.backend.security.ApiKeyLookup;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ApiKeyService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ApiKeyRepository apiKeyRepository;
    private final TenantRepository tenantRepository;
    private final ApiKeyLookup apiKeyLookup;

    @Transactional
    public ApiKeyResponse create(UUID tenantId, CreateApiKeyRequest request) {
        if (!tenantRepository.existsById(tenantId)) {
            throw new NotFoundException("Tenant not found");
        }
        String prefix = randomHex(6);      // 12 hex chars, not secret: used to find the row quickly
        String secret = randomHex(32);     // 64 hex chars = 256 random bits
        String fullKey = "pg_live_" + prefix + "_" + secret;
        ApiKey apiKey = new ApiKey();
        apiKey.setTenantId(tenantId);
        apiKey.setName(request.name());
        apiKey.setPrefix(prefix);
        apiKey.setKeyHash(ApiKeyHasher.hash(fullKey));   // only the hash is stored, never the key
        ApiKey saved = apiKeyRepository.saveAndFlush(apiKey);
        return ApiKeyResponse.from(saved, fullKey);      // the full key leaves the system here, once
    }
    @Transactional(readOnly = true)
    public List<ApiKeyResponse> list(UUID tenantId) {
        return apiKeyRepository.findAllByTenantIdOrderByCreatedAtDesc(tenantId).stream()
                .map(ApiKeyResponse::from)
                .toList();
    }

    @Transactional
    public void revoke(UUID tenantId, UUID id) {
        ApiKey apiKey = apiKeyRepository.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> new NotFoundException("API key not found"));
        apiKey.setActive(false);   // not deleted: the row stays for history, the key just stops working
        evictFromCacheAfterCommit(apiKey.getPrefix());
    }

    // Evict AFTER the commit. If we evicted before, a request could reload the still-active row
    // from the DB in the gap and cache it again for 60 s.
    private void evictFromCacheAfterCommit(String prefix) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    apiKeyLookup.invalidate(prefix);
                }
            });
        } else {
            apiKeyLookup.invalidate(prefix);
        }
    }

    private String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
