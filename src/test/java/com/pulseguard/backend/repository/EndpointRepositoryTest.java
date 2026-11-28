package com.pulseguard.backend.repository;

import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.entity.Tenant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest   // starts only the JPA part of Spring
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)   // use the container DB, not an in-memory one
@Testcontainers
class EndpointRepositoryTest {

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));   // same Asia/Calcutta fix as in main()
    }

    @Container
    @ServiceConnection   // Spring points the datasource at this container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");

    @Autowired
    TenantRepository tenantRepository;

    @Autowired
    EndpointRepository endpointRepository;

    @Test
    void saveAndFindEndpoint() {
        Tenant tenant = new Tenant();
        tenant.setName("Test Bank");
        tenant = tenantRepository.save(tenant);

        Endpoint endpoint = new Endpoint();
        endpoint.setTenantId(tenant.getId());
        endpoint.setUrl("https://shop.example.com/webhook");
        endpoint.setEventTypes(List.of("payment.succeeded"));
        endpoint.setSecretEnc(new byte[]{1, 2, 3});
        endpoint = endpointRepository.saveAndFlush(endpoint);   // flush = really write to the DB now

        var found = endpointRepository.findByIdAndTenantId(endpoint.getId(), tenant.getId());

        assertThat(found).isPresent();
        assertThat(found.get().getUrl()).isEqualTo("https://shop.example.com/webhook");
        assertThat(found.get().getEventTypes()).containsExactly("payment.succeeded");
        assertThat(found.get().getState()).isEqualTo(EndpointState.ACTIVE);   // default worked
        assertThat(found.get().getCreatedAt()).isNotNull();
    }
}
