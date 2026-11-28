package com.pulseguard.backend.repository;

import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EndpointRepository extends JpaRepository<Endpoint, UUID> {

    List<Endpoint> findAllByTenantIdAndState(UUID tenantId, EndpointState state);

    // always look up WITH the tenant, never by id alone (a tenant must only see its own rows)
    Optional<Endpoint> findByIdAndTenantId(UUID id, UUID tenantId);

    // first page: newest first. The Pageable only sets the LIMIT (page 0), no count query is run.
    List<Endpoint> findByTenantIdOrderByCreatedAtDescIdDesc(UUID tenantId, Pageable pageable);

    // next pages: only rows that come AFTER the cursor row in (createdAt DESC, id DESC) order
    @Query("""
            SELECT e FROM Endpoint e
            WHERE e.tenantId = :tenantId
              AND (e.createdAt < :createdAt OR (e.createdAt = :createdAt AND e.id < :id))
            ORDER BY e.createdAt DESC, e.id DESC
            """)
    List<Endpoint> findPageAfter(@Param("tenantId") UUID tenantId,
                                 @Param("createdAt") Instant createdAt,
                                 @Param("id") UUID id,
                                 Pageable pageable);
}
