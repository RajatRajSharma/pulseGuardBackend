package com.pulseguard.backend.repository;

import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.Tenant;
import com.pulseguard.backend.util.EndpointCursor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class EndpointPaginationTest {

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");

    @Autowired TenantRepository tenantRepository;
    @Autowired EndpointRepository endpointRepository;
    @Autowired JdbcTemplate jdbc;

    private UUID newTenant() {
        Tenant tenant = new Tenant();
        tenant.setName("Page Bank");
        return tenantRepository.saveAndFlush(tenant).getId();
    }

    private void insertEndpoint(UUID tenantId, String createdAt) {
        jdbc.update("""
                INSERT INTO endpoint (id, tenant_id, url, event_types, secret_enc, created_at)
                VALUES (?, ?, 'https://a.example.com', ARRAY['x'], decode('01', 'hex'), ?::timestamptz)
                """, UUID.randomUUID(), tenantId, createdAt);
    }

    // walks through all pages with the given page size and returns every id in the order received
    private List<UUID> walkAllPages(UUID tenantId, int size) {
        List<UUID> seen = new ArrayList<>();
        List<Endpoint> rows = endpointRepository.findByTenantIdOrderByCreatedAtDescIdDesc(tenantId, PageRequest.of(0, size + 1));
        while (true) {
            boolean hasMore = rows.size() > size;
            List<Endpoint> page = hasMore ? rows.subList(0, size) : rows;
            page.forEach(e -> seen.add(e.getId()));
            if (!hasMore) {
                return seen;
            }
            EndpointCursor cursor = EndpointCursor.of(page.get(size - 1));
            rows = endpointRepository.findPageAfter(tenantId, cursor.createdAt(), cursor.id(), PageRequest.of(0, size + 1));
        }
    }

    @Test
    void pagesCoverEveryRowExactlyOnce() {
        UUID tenantId = newTenant();
        for (int i = 1; i <= 5; i++) {
            insertEndpoint(tenantId, "2026-01-0" + i + "T00:00:00Z");
        }

        List<UUID> seen = walkAllPages(tenantId, 2);   // pages of 2, 2, 1

        assertThat(seen).hasSize(5).doesNotHaveDuplicates();
    }

    @Test
    void rowsWithTheSameTimestampAreNotSkippedOrRepeated() {
        UUID tenantId = newTenant();
        for (int i = 0; i < 5; i++) {
            insertEndpoint(tenantId, "2026-02-01T00:00:00Z");   // all five tie on created_at
        }

        List<UUID> seen = walkAllPages(tenantId, 2);

        assertThat(seen).hasSize(5).doesNotHaveDuplicates();
    }

    @Test
    void otherTenantsRowsAreNeverReturned() {
        UUID mine = newTenant();
        UUID other = newTenant();
        insertEndpoint(mine, "2026-03-01T00:00:00Z");
        insertEndpoint(other, "2026-03-02T00:00:00Z");

        List<UUID> seen = walkAllPages(mine, 10);

        assertThat(seen).hasSize(1);
    }

    @Test
    void newestComesFirst() {
        UUID tenantId = newTenant();
        insertEndpoint(tenantId, "2026-04-01T00:00:00Z");
        insertEndpoint(tenantId, "2026-04-03T00:00:00Z");
        insertEndpoint(tenantId, "2026-04-02T00:00:00Z");

        List<Endpoint> rows = endpointRepository.findByTenantIdOrderByCreatedAtDescIdDesc(tenantId, PageRequest.of(0, 10));

        assertThat(rows).extracting(e -> e.getCreatedAt().toString())
                .containsExactly("2026-04-03T00:00:00Z", "2026-04-02T00:00:00Z", "2026-04-01T00:00:00Z");
    }
}
