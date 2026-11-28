package com.pulseguard.backend.api;

import com.pulseguard.backend.support.AbstractApiTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SecurityApiTest extends AbstractApiTest {

    private static final String ENDPOINTS = "/api/v1/endpoints";

    // ---------- 401: missing or bad key ----------

    @Test
    void noCredentialsGivesProblemJson401() throws Exception {
        mvc.perform(get(ENDPOINTS))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.title").value("Unauthorized"));
    }

    @Test
    void keysInTheWrongShapeAreRejected() throws Exception {
        for (String bad : new String[]{"garbage", "pg_live_abc", "Bearer", "pg_live_" + "g".repeat(12) + "_" + "0".repeat(64)}) {
            mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + bad))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    void wellFormedButUnknownKeyIsRejected() throws Exception {
        String unknown = "pg_live_" + "a".repeat(12) + "_" + "b".repeat(64);

        mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + unknown))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void realPrefixWithWrongSecretIsRejected() throws Exception {
        String key = newKey(newTenant());
        String wrongSecret = key.substring(0, key.length() - 1) + (key.endsWith("0") ? "1" : "0");

        mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + wrongSecret))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void revokedKeyIsRejected() throws Exception {
        String tenant = newTenant();
        String key = newKey(tenant);
        mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + key)).andExpect(status().isOk());

        String keyId = jdbc.queryForObject("SELECT id::text FROM api_key WHERE prefix = ?", String.class, key.split("_")[2]);
        mvc.perform(delete("/api/v1/api-keys/" + keyId)
                        .header("Authorization", admin()).header("X-Tenant-Id", tenant))
                .andExpect(status().isNoContent());

        mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + key))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void keyLookupIsCachedSoADirectDbChangeIsNotSeenUntilTheTtlEnds() throws Exception {
        String key = newKey(newTenant());
        mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + key)).andExpect(status().isOk());   // fills the cache

        // flip the flag behind the app's back (no cache invalidation) -> the 60 s trade-off, on purpose
        jdbc.update("UPDATE api_key SET active = false WHERE prefix = ?", key.split("_")[2]);

        mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + key)).andExpect(status().isOk());
    }

    @Test
    void everyKindOfFailureLooksTheSameFromOutside() throws Exception {
        String key = newKey(newTenant());
        String wrongSecret = key.substring(0, key.length() - 1) + (key.endsWith("0") ? "1" : "0");
        String unknown = "pg_live_" + "a".repeat(12) + "_" + "b".repeat(64);

        String missing = mvc.perform(get(ENDPOINTS)).andReturn().getResponse().getContentAsString();
        String garbage = mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer garbage"))
                .andReturn().getResponse().getContentAsString();
        String unknownKey = mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + unknown))
                .andReturn().getResponse().getContentAsString();
        String badSecret = mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + wrongSecret))
                .andReturn().getResponse().getContentAsString();

        assertThat(garbage).isEqualTo(missing);
        assertThat(unknownKey).isEqualTo(missing);
        assertThat(badSecret).isEqualTo(missing);
    }

    // ---------- valid key ----------

    @Test
    void validKeyWorksAndIsRecordedAsUsed() throws Exception {
        String tenant = newTenant();
        String key = newKey(tenant);
        String prefix = key.split("_")[2];
        assertThat(jdbc.queryForObject("SELECT last_used_at FROM api_key WHERE prefix = ?", java.sql.Timestamp.class, prefix))
                .isNull();

        mvc.perform(get(ENDPOINTS).header("Authorization", "Bearer " + key))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT last_used_at FROM api_key WHERE prefix = ?", java.sql.Timestamp.class, prefix))
                .isNotNull();
    }

    @Test
    void unknownUrlWithAValidKeyIsA404NotMaskedBySecurity() throws Exception {
        mvc.perform(get("/api/v1/does-not-exist").header("Authorization", bearer(newTenant())))
                .andExpect(status().isNotFound());
    }

    // ---------- 403: logged in, wrong kind of login ----------

    @Test
    void adminLoginCannotCallTheDataApi() throws Exception {
        mvc.perform(get(ENDPOINTS).header("Authorization", admin()))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(403));
    }

    @Test
    void apiKeyCannotManageApiKeys() throws Exception {
        mvc.perform(get("/api/v1/api-keys")
                        .header("Authorization", bearer(newTenant()))
                        .header("X-Tenant-Id", UUID.randomUUID().toString()))
                .andExpect(status().isForbidden());
    }

    // ---------- key management needs the admin login ----------

    @Test
    void apiKeyManagementWithoutLoginIsUnauthorized() throws Exception {
        mvc.perform(get("/api/v1/api-keys").header("X-Tenant-Id", newTenant()))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    @Test
    void wrongAdminPasswordIsUnauthorizedProblemJson() throws Exception {
        String wrong = "Basic " + java.util.Base64.getEncoder().encodeToString("admin:wrong".getBytes());

        MvcResult result = mvc.perform(get("/api/v1/api-keys")
                        .header("Authorization", wrong).header("X-Tenant-Id", newTenant()))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andReturn();

        JsonNode body = json(result);
        assertThat(body.get("title").asString()).isEqualTo("Unauthorized");
    }

    // ---------- public ----------

    @Test
    void healthCheckIsPublic() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void otherActuatorEndpointsAreNotPublic() throws Exception {
        mvc.perform(get("/actuator/env")).andExpect(status().isUnauthorized());
    }
}
