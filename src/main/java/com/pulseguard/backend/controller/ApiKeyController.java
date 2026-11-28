package com.pulseguard.backend.controller;

import com.pulseguard.backend.dto.request.CreateApiKeyRequest;
import com.pulseguard.backend.dto.response.ApiKeyResponse;
import com.pulseguard.backend.service.ApiKeyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/api-keys")
@RequiredArgsConstructor
public class ApiKeyController {
    private final ApiKeyService apiKeyService;

    @PostMapping
    public ResponseEntity<ApiKeyResponse> create(
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @Valid @RequestBody CreateApiKeyRequest request) {
        ApiKeyResponse created = apiKeyService.create(tenantId, request);
        return ResponseEntity
                .created(URI.create("/api/v1/api-keys/" + created.id()))
                .body(created);
    }

    @GetMapping
    public List<ApiKeyResponse> list(@RequestHeader("X-Tenant-Id") UUID tenantId) {
        return apiKeyService.list(tenantId);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revoke(@RequestHeader("X-Tenant-Id") UUID tenantId,
                                       @PathVariable UUID id) {
        apiKeyService.revoke(tenantId, id);
        return ResponseEntity.noContent().build();
    }
}
