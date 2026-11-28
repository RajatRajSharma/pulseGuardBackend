package com.pulseguard.backend.repository;

import com.pulseguard.backend.entity.ApiKey;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {

    // used by the auth filter on every request
    Optional<ApiKey> findByPrefix(String prefix);

    List<ApiKey> findAllByTenantIdOrderByCreatedAtDesc(UUID tenantId);

    Optional<ApiKey> findByIdAndTenantId(UUID id, UUID tenantId);

    // one targeted UPDATE (not load + save), so it can never overwrite a revoke that happens at the same moment
    @Transactional
    @Modifying
    @Query("UPDATE ApiKey k SET k.lastUsedAt = :now WHERE k.id = :id")
    void updateLastUsedAt(@Param("id") UUID id, @Param("now") Instant now);
}
