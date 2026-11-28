package com.pulseguard.backend.repository;

import com.pulseguard.backend.entity.Tenant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface TenantRepository extends JpaRepository<Tenant, UUID> {

    // only the one number we need, not the whole tenant row
    @Query("SELECT t.ratePerMinute FROM Tenant t WHERE t.id = :id")
    Optional<Integer> findRatePerMinuteById(@Param("id") UUID id);
}
