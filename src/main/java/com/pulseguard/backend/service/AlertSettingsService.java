package com.pulseguard.backend.service;

import com.pulseguard.backend.dto.request.UpdateAlertSettingsRequest;
import com.pulseguard.backend.dto.response.AlertSettingsResponse;
import com.pulseguard.backend.entity.AlertSettings;
import com.pulseguard.backend.exception.BadRequestException;
import com.pulseguard.backend.exception.NotFoundException;
import com.pulseguard.backend.repository.AlertSettingsRepository;
import com.pulseguard.backend.repository.TenantRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AlertSettingsService {

    private final AlertSettingsRepository settings;
    private final TenantRepository tenants;

    @Transactional(readOnly = true)
    public AlertSettingsResponse get(UUID tenantId) {
        return settings.findById(tenantId).map(AlertSettingsResponse::from).orElseGet(AlertSettingsResponse::defaults);
    }

    /** Replaces the tenant's settings (PUT): what is not sent falls back to the default, so the result is predictable. */
    @Transactional
    public AlertSettingsResponse put(UUID tenantId, UpdateAlertSettingsRequest request) {
        boolean hasEmail = request.email() != null && !request.email().isBlank();
        if (request.enabled() && !hasEmail) {
            throw new BadRequestException("email is required when alerts are enabled");
        }
        if (!tenants.existsById(tenantId)) {
            throw new NotFoundException("Tenant not found");
        }

        AlertSettings row = settings.findById(tenantId).orElseGet(() -> {
            AlertSettings created = new AlertSettings();
            created.setTenantId(tenantId);
            return created;
        });
        row.setEnabled(request.enabled());
        row.setEmail(hasEmail ? request.email().trim() : null);
        row.setOnDeadLetter(request.onDeadLetter() == null || request.onDeadLetter());
        row.setOnEndpointPaused(request.onEndpointPaused() == null || request.onEndpointPaused());
        row.setUpdatedAt(Instant.now());
        return AlertSettingsResponse.from(settings.save(row));
    }
}
