package com.pulseguard.backend.repository;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.delivery.DeliveryStatus;
import com.pulseguard.backend.util.Uuids;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * Writes delivery history with plain SQL. JPA is not used here because the tables are partitioned and
 * their primary key includes the partition column {@code created_at}.
 *
 * Every write is safe to repeat: Kafka may hand the same message to the worker twice (at-least-once),
 * and the second write must not create a second attempt row.
 */
@Repository
public class DeliveryRepository {

    private final JdbcTemplate jdbc;

    public DeliveryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** What one outcome means for the database rows. */
    private record Row(DeliveryStatus status, Integer httpStatus, Integer latencyMs, String errorClass) {}

    /**
     * Stores the result of one attempt: the delivery row and the attempt row, in one transaction.
     * Calling it again with the same message does not add a second attempt row.
     */
    @Transactional
    public void record(DeliveryMessage message, DeliveryOutcome outcome) {
        Row row = toRow(outcome);
        // Same value every time for the same message, so a repeat hits the same partition and the same unique key.
        // Truncated to microseconds because that is all Postgres stores; without it the repeat could differ by nanoseconds.
        OffsetDateTime createdAt = toUtc(message.createdAt().truncatedTo(ChronoUnit.MICROS));

        // The WHERE clause keeps an older attempt from overwriting a newer one (for example a late repeat of
        // attempt 1 must not turn a DELIVERED attempt 2 back into RETRYING).
        jdbc.update("""
                INSERT INTO delivery (id, event_id, endpoint_id, tenant_id, event_type, payload, status, attempt_count, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (id, created_at) DO UPDATE
                   SET status = EXCLUDED.status, attempt_count = EXCLUDED.attempt_count
                 WHERE delivery.attempt_count <= EXCLUDED.attempt_count
                """,
                message.deliveryId(), message.eventId(), message.endpointId(), message.tenantId(),
                message.eventType(), message.payloadJson(), row.status().name(), message.attempt(), createdAt);

        // The unique key (delivery_id, attempt_no, delivery_created_at) makes a repeated attempt a no-op.
        jdbc.update("""
                INSERT INTO delivery_attempt (id, delivery_id, delivery_created_at, attempt_no, http_status, latency_ms, error_class)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (delivery_id, attempt_no, delivery_created_at) DO NOTHING
                """,
                Uuids.v7(), message.deliveryId(), createdAt, message.attempt(),
                row.httpStatus(), row.latencyMs(), row.errorClass());
    }

    private static Row toRow(DeliveryOutcome outcome) {
        return switch (outcome) {
            case DeliveryOutcome.Success s ->
                    new Row(DeliveryStatus.DELIVERED, s.status(), (int) s.latencyMs(), null);
            case DeliveryOutcome.Retryable r ->
                    new Row(DeliveryStatus.RETRYING, r.status(), null, r.reason());
            // Status 0 means "no HTTP reply"; the column uses null for that.
            case DeliveryOutcome.Permanent p ->
                    new Row(DeliveryStatus.DLQ, p.status() == 0 ? null : p.status(), null, p.reason());
        };
    }

    private static OffsetDateTime toUtc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);   // the Postgres driver cannot bind a bare Instant
    }
}
