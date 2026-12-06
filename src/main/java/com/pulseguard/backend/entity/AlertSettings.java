package com.pulseguard.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/** Who is told when something fails. One row per tenant; no row means no alerts. */
@Entity
@Table(name = "alert_setting")
@Getter @Setter @NoArgsConstructor
public class AlertSettings {

    @Id
    @Column(name = "tenant_id")
    private UUID tenantId;   // the tenant's own id: there is at most one row per tenant

    @Column(nullable = false)
    private boolean enabled;

    private String email;

    @Column(name = "on_dead_letter", nullable = false)
    private boolean onDeadLetter = true;

    @Column(name = "on_endpoint_paused", nullable = false)
    private boolean onEndpointPaused = true;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();
}
