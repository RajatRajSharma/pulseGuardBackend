package com.pulseguard.backend.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UuidGenerator;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "endpoint")
@Getter @Setter @NoArgsConstructor
public class Endpoint {

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;

    @Column(name = "tenant_id", nullable = false)
    private UUID tenantId;

    @Column(nullable = false)
    private String url;

    @JdbcTypeCode(SqlTypes.ARRAY)   // maps List<String> to the Postgres text[] column
    @Column(name = "event_types", nullable = false, columnDefinition = "text[]")
    private List<String> eventTypes = new ArrayList<>();

    @Column(name = "secret_enc", nullable = false)
    private byte[] secretEnc;

    @Enumerated(EnumType.STRING)    // store the NAME ("ACTIVE"), never the number
    @Column(nullable = false)
    private EndpointState state = EndpointState.ACTIVE;

    @Column(name = "max_concurrency", nullable = false)
    private int maxConcurrency = 20;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
}
