package com.pulseguard.backend.repository;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class DeliveryTablesMigrationTest {

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void deliveryRowGoesIntoTodaysPartition() {
        UUID deliveryId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO delivery (id, event_id, endpoint_id, tenant_id, event_type, payload)
                VALUES (?, ?, ?, ?, 'payment.succeeded', '{}')
                """, deliveryId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        // tableoid::regclass = which physical table the row really landed in
        String table = jdbc.queryForObject(
                "SELECT tableoid::regclass::text FROM delivery WHERE id = ?", String.class, deliveryId);

        assertThat(table).startsWith("delivery_20");          // a daily partition, not delivery_default
        assertThat(table).isNotEqualTo("delivery_default");
    }

    @Test
    void sameAttemptCannotBeInsertedTwice() {
        UUID deliveryId = UUID.randomUUID();
        String sql = """
                INSERT INTO delivery_attempt (id, delivery_id, delivery_created_at, attempt_no, http_status, latency_ms)
                VALUES (?, ?, now(), 1, 200, 12)
                """;
        // delivery_created_at is fixed with a literal so both inserts use the identical value
        String fixedSql = sql.replace("now()", "'2026-01-01T00:00:00Z'");

        jdbc.update(fixedSql, UUID.randomUUID(), deliveryId);

        assertThatThrownBy(() -> jdbc.update(fixedSql, UUID.randomUUID(), deliveryId))
                .isInstanceOf(DuplicateKeyException.class);   // unique (delivery_id, attempt_no, delivery_created_at)
    }
}
