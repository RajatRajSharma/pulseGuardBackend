package com.pulseguard.backend.repository;

import com.pulseguard.backend.entity.AlertSettings;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** The id is the tenant id, so {@code findById(tenantId)} is already tenant-scoped. */
public interface AlertSettingsRepository extends JpaRepository<AlertSettings, UUID> {
}
