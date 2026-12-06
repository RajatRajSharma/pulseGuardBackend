package com.pulseguard.backend.repository;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Import(DeliveryRepository.class)
class DeliveryRepositoryTest {

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");

    @Autowired DeliveryRepository repository;
    @Autowired JdbcTemplate jdbc;

    private DeliveryMessage message(int attempt, DeliveryMessage first) {
        return new DeliveryMessage(first.schemaVersion(), first.eventId(), first.deliveryId(), first.endpointId(),
                first.tenantId(), first.eventType(), first.payloadJson(), attempt, first.createdAt(), first.createdAt(),
                first.traceId());
    }

    private DeliveryMessage firstMessage() {
        // Instant.now() has nanoseconds; the repository must still treat a repeat as the same row.
        return DeliveryMessage.firstAttempt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "payment.succeeded", "{\"amount\":10}", Instant.now());
    }

    private int attemptRows(UUID deliveryId) {
        return jdbc.queryForObject("SELECT count(*) FROM delivery_attempt WHERE delivery_id = ?", Integer.class, deliveryId);
    }

    private String status(UUID deliveryId) {
        return jdbc.queryForObject("SELECT status FROM delivery WHERE id = ?", String.class, deliveryId);
    }

    @Test
    void successCreatesDeliveredDeliveryAndOneAttempt() {
        DeliveryMessage message = firstMessage();

        repository.record(message, new DeliveryOutcome.Success(200, 25));

        assertThat(status(message.deliveryId())).isEqualTo("DELIVERED");
        assertThat(jdbc.queryForMap("SELECT http_status, latency_ms, error_class FROM delivery_attempt WHERE delivery_id = ?",
                message.deliveryId()))
                .containsEntry("http_status", 200).containsEntry("latency_ms", 25).containsEntry("error_class", null);
    }

    @Test
    void sameMessageTwiceKeepsOneDeliveryAndOneAttempt() {
        DeliveryMessage message = firstMessage();
        DeliveryOutcome outcome = new DeliveryOutcome.Retryable(500, "HTTP 500", null);

        repository.record(message, outcome);
        repository.record(message, outcome);   // Kafka handed the same message out twice

        assertThat(attemptRows(message.deliveryId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery WHERE id = ?", Integer.class, message.deliveryId()))
                .isEqualTo(1);
    }

    @Test
    void laterAttemptUpdatesTheDeliveryAndAddsAnAttemptRow() {
        DeliveryMessage first = firstMessage();

        repository.record(first, new DeliveryOutcome.Retryable(503, "HTTP 503", null));
        repository.record(message(2, first), new DeliveryOutcome.Success(200, 10));

        assertThat(status(first.deliveryId())).isEqualTo("DELIVERED");
        assertThat(attemptRows(first.deliveryId())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM delivery WHERE id = ?", Integer.class, first.deliveryId()))
                .isEqualTo(2);
    }

    @Test
    void lateRepeatOfAnOlderAttemptDoesNotMoveTheStatusBack() {
        DeliveryMessage first = firstMessage();

        repository.record(first, new DeliveryOutcome.Retryable(503, "HTTP 503", null));
        repository.record(message(2, first), new DeliveryOutcome.Success(200, 10));
        repository.record(first, new DeliveryOutcome.Retryable(503, "HTTP 503", null));   // old message arrives again

        assertThat(status(first.deliveryId())).isEqualTo("DELIVERED");
        assertThat(attemptRows(first.deliveryId())).isEqualTo(2);
    }

    @Test
    void permanentFailureWithoutReplyStoresNullStatusAndTheReason() {
        DeliveryMessage message = firstMessage();

        repository.record(message, new DeliveryOutcome.Permanent(0, "endpoint not found"));

        assertThat(status(message.deliveryId())).isEqualTo("DLQ");
        assertThat(jdbc.queryForMap("SELECT http_status, error_class FROM delivery_attempt WHERE delivery_id = ?",
                message.deliveryId()))
                .containsEntry("http_status", null).containsEntry("error_class", "endpoint not found");
    }
}
