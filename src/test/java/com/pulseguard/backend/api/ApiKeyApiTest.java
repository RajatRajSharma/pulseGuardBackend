package com.pulseguard.backend.api;

import com.pulseguard.backend.security.ApiKeyHasher;
import com.pulseguard.backend.support.AbstractApiTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ApiKeyApiTest extends AbstractApiTest {

    private JsonNode createKey(String tenant, String name) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", admin()).header("X-Tenant-Id", tenant)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andReturn();
        return json(result);
    }

    @Test
    void createReturnsTheFullKeyInTheExpectedFormat() throws Exception {
        JsonNode created = createKey(newTenant(), "payments-service");

        String key = created.get("key").asString();
        assertThat(key).matches("pg_live_[0-9a-f]{12}_[0-9a-f]{64}");
        assertThat(created.get("prefix").asString()).isEqualTo(key.split("_")[2]);
        assertThat(created.get("name").asString()).isEqualTo("payments-service");
        assertThat(created.get("active").asBoolean()).isTrue();
    }

    @Test
    void twoKeysAreNeverTheSame() throws Exception {
        String tenant = newTenant();

        String first = createKey(tenant, "a").get("key").asString();
        String second = createKey(tenant, "b").get("key").asString();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void onlyTheHashIsStoredNeverTheKey() throws Exception {
        JsonNode created = createKey(newTenant(), "k");
        String id = created.get("id").asString();
        String key = created.get("key").asString();
        String secretPart = key.split("_")[3];

        byte[] storedHash = jdbc.queryForObject("SELECT key_hash FROM api_key WHERE id = ?::uuid", byte[].class, id);
        String wholeRow = jdbc.queryForObject("SELECT row_to_json(a)::text FROM api_key a WHERE id = ?::uuid", String.class, id);

        assertThat(ApiKeyHasher.matches(key, storedHash)).isTrue();
        assertThat(wholeRow).doesNotContain(secretPart).doesNotContain(key);
    }

    @Test
    void listNeverShowsTheKeyAgain() throws Exception {
        String tenant = newTenant();
        createKey(tenant, "k");

        mvc.perform(get("/api/v1/api-keys").header("Authorization", admin()).header("X-Tenant-Id", tenant))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].key").doesNotExist())
                .andExpect(jsonPath("$[0].prefix").exists());
    }

    @Test
    void listOnlyShowsTheTenantsOwnKeys() throws Exception {
        String mine = newTenant();
        String other = newTenant();
        createKey(mine, "mine");
        createKey(other, "theirs");

        mvc.perform(get("/api/v1/api-keys").header("Authorization", admin()).header("X-Tenant-Id", mine))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].name").value("mine"));
    }

    @Test
    void revokeDisablesTheKeyButKeepsTheRow() throws Exception {
        String tenant = newTenant();
        String id = createKey(tenant, "k").get("id").asString();

        mvc.perform(delete("/api/v1/api-keys/" + id).header("Authorization", admin()).header("X-Tenant-Id", tenant))
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT active FROM api_key WHERE id = ?::uuid", Boolean.class, id)).isFalse();
        mvc.perform(get("/api/v1/api-keys").header("Authorization", admin()).header("X-Tenant-Id", tenant))
                .andExpect(jsonPath("$[0].active").value(false));
    }

    @Test
    void anotherTenantCannotRevokeMyKey() throws Exception {
        String tenant = newTenant();
        String id = createKey(tenant, "k").get("id").asString();

        mvc.perform(delete("/api/v1/api-keys/" + id).header("Authorization", admin()).header("X-Tenant-Id", newTenant()))
                .andExpect(status().isNotFound());

        assertThat(jdbc.queryForObject("SELECT active FROM api_key WHERE id = ?::uuid", Boolean.class, id)).isTrue();
    }

    @Test
    void revokingAnUnknownKeyIsNotFound() throws Exception {
        mvc.perform(delete("/api/v1/api-keys/" + UUID.randomUUID()).header("Authorization", admin()).header("X-Tenant-Id", newTenant()))
                .andExpect(status().isNotFound());
    }

    @Test
    void blankNameIsRejected() throws Exception {
        mvc.perform(post("/api/v1/api-keys").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", admin()).header("X-Tenant-Id", newTenant()).content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.name").exists());
    }

    @Test
    void unknownTenantIsNotFound() throws Exception {
        mvc.perform(post("/api/v1/api-keys").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", admin()).header("X-Tenant-Id", UUID.randomUUID().toString()).content("{\"name\":\"x\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void missingTenantHeaderIsBadRequest() throws Exception {
        mvc.perform(get("/api/v1/api-keys").header("Authorization", admin())).andExpect(status().isBadRequest());
    }
}
