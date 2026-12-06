package com.pulseguard.backend.support;

import com.pulseguard.backend.dto.request.CreateApiKeyRequest;
import com.pulseguard.backend.entity.Tenant;
import com.pulseguard.backend.repository.TenantRepository;
import com.pulseguard.backend.service.ApiKeyService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

// API tests use a fake publisher: no broker, no topic creation, and the delivery consumer stays off
@SpringBootTest(properties = {"spring.kafka.admin.auto-create=false", "pulseguard.delivery.consumer.enabled=false"})
@AutoConfigureMockMvc
@Import({PostgresTestConfig.class, RedisTestConfig.class, FakePublisherConfig.class})
public abstract class AbstractApiTest {

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Autowired protected MockMvc mvc;
    @Autowired protected TenantRepository tenants;
    @Autowired protected ApiKeyService apiKeyService;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected RecordingEventPublisher publisher;

    @BeforeEach
    void resetPublisher() {
        publisher.reset();
    }

    private final Map<String, String> keysByTenant = new HashMap<>();

    protected String newTenant() {
        Tenant tenant = new Tenant();
        tenant.setName("Test " + UUID.randomUUID());
        return tenants.save(tenant).getId().toString();
    }

    /** A brand new API key for this tenant: the full key, e.g. pg_live_xxxx_yyyy. */
    protected String newKey(String tenantId) {
        return apiKeyService.create(UUID.fromString(tenantId), new CreateApiKeyRequest("test-key")).key();
    }

    /** "Bearer <key>" for this tenant (one key per tenant is created and reused in a test). */
    protected String bearer(String tenantId) {
        return "Bearer " + keysByTenant.computeIfAbsent(tenantId, this::newKey);
    }

    /** The temporary admin login (basic auth) used to manage API keys until JWT login exists. */
    protected String admin() {
        String credentials = "admin:admin123";
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    protected JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString());
    }
}
