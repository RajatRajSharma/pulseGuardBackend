package com.pulseguard.backend.repository;

import com.pulseguard.backend.delivery.DeliveryStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Reads failed deliveries and writes replays, with plain SQL (the delivery table is partitioned). */
@Repository
public class ReplayRepository {

    /** A replay that was already done, found again by its idempotency key. */
    public record DoneReplay(UUID originalDeliveryId, UUID newDeliveryId) {}

    private static final String SELECT_DELIVERY = """
            SELECT id, event_id, endpoint_id, tenant_id, event_type, payload, status, created_at, replayed_at
              FROM delivery
            """;

    private static final RowMapper<StoredDelivery> MAPPER = ReplayRepository::map;

    private final JdbcTemplate jdbc;

    public ReplayRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static StoredDelivery map(ResultSet rs, int row) throws SQLException {
        OffsetDateTime replayedAt = rs.getObject("replayed_at", OffsetDateTime.class);
        return new StoredDelivery(
                rs.getObject("id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getObject("endpoint_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("event_type"),
                rs.getString("payload"),
                DeliveryStatus.valueOf(rs.getString("status")),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                replayedAt == null ? null : replayedAt.toInstant());
    }

    /** The tenant is part of the query: a delivery of another tenant is simply not found. */
    @Transactional(readOnly = true)
    public Optional<StoredDelivery> findOwned(UUID tenantId, UUID deliveryId) {
        return jdbc.query(SELECT_DELIVERY + " WHERE id = ? AND tenant_id = ?", MAPPER, deliveryId, tenantId)
                .stream().findFirst();
    }

    /** The oldest failed-for-good deliveries of one endpoint that were not replayed yet. */
    @Transactional(readOnly = true)
    public List<StoredDelivery> findReplayable(UUID tenantId, UUID endpointId, int limit) {
        return jdbc.query(SELECT_DELIVERY + """
                 WHERE tenant_id = ? AND endpoint_id = ? AND status = 'DLQ' AND replayed_at IS NULL
                 ORDER BY created_at, id
                 LIMIT ?
                """, MAPPER, tenantId, endpointId, limit);
    }

    @Transactional(readOnly = true)
    public Optional<DoneReplay> findByIdempotencyKey(UUID tenantId, String key) {
        return jdbc.query("""
                        SELECT original_delivery_id, new_delivery_id FROM replay_audit
                         WHERE tenant_id = ? AND idempotency_key = ?
                        """,
                (rs, row) -> new DoneReplay(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)),
                tenantId, key).stream().findFirst();
    }

    /**
     * Creates the new delivery (PENDING), marks the failed one as replayed, and writes the audit row, in one transaction.
     * A second use of the same idempotency key throws DuplicateKeyException and changes nothing.
     */
    @Transactional
    public void insertReplay(StoredDelivery original, UUID newDeliveryId, Instant newCreatedAt, UUID auditId,
                             String requestedBy, String idempotencyKey, UUID bulkId) {
        jdbc.update("""
                INSERT INTO delivery (id, event_id, endpoint_id, tenant_id, event_type, payload, status, attempt_count, created_at, replay_of)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)
                """,
                newDeliveryId, original.eventId(), original.endpointId(), original.tenantId(), original.eventType(),
                original.payload(), utc(newCreatedAt), original.id());

        jdbc.update("UPDATE delivery SET replayed_at = now() WHERE id = ? AND created_at = ?",
                original.id(), utc(original.createdAt()));

        jdbc.update("""
                INSERT INTO replay_audit (id, tenant_id, original_delivery_id, new_delivery_id, requested_by, idempotency_key, bulk_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                auditId, original.tenantId(), original.id(), newDeliveryId, requestedBy, idempotencyKey, bulkId);
    }

    /** Takes a replay back when its message could not be queued, so no delivery stays PENDING with nothing behind it. */
    @Transactional
    public void undoReplay(StoredDelivery original, UUID newDeliveryId, Instant newCreatedAt, UUID auditId) {
        jdbc.update("DELETE FROM delivery WHERE id = ? AND created_at = ?", newDeliveryId, utc(newCreatedAt));
        jdbc.update("DELETE FROM replay_audit WHERE id = ?", auditId);
        jdbc.update("UPDATE delivery SET replayed_at = ? WHERE id = ? AND created_at = ?",
                original.replayedAt() == null ? null : utc(original.replayedAt()), original.id(), utc(original.createdAt()));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
