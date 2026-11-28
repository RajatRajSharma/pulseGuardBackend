package com.pulseguard.backend.api;

import com.pulseguard.backend.security.SecretCipher;
import com.pulseguard.backend.support.AbstractApiTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EndpointApiTest extends AbstractApiTest {

    @Autowired SecretCipher cipher;

    private JsonNode createEndpoint(String tenant, String url) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/endpoints")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", bearer(tenant))
                        .content("{\"url\":\"" + url + "\",\"eventTypes\":[\"payment.succeeded\"]}"))
                .andExpect(status().isCreated())
                .andReturn();
        return json(result);
    }

    // ---------- create ----------

    @Test
    void createReturnsDefaultsAndTheSecretOnce() throws Exception {
        JsonNode created = createEndpoint(newTenant(), "https://shop.example.com/webhook");

        assertThat(created.get("state").asString()).isEqualTo("ACTIVE");
        assertThat(created.get("maxConcurrency").asInt()).isEqualTo(20);
        assertThat(created.get("secret").asString()).startsWith("whsec_").hasSizeGreaterThan(40);
    }

    @Test
    void secretIsStoredEncryptedAndCanBeDecrypted() throws Exception {
        JsonNode created = createEndpoint(newTenant(), "https://shop.example.com/webhook");
        String id = created.get("id").asString();
        String secret = created.get("secret").asString();

        byte[] stored = jdbc.queryForObject("SELECT secret_enc FROM endpoint WHERE id = ?::uuid", byte[].class, id);

        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("whsec_");
        assertThat(cipher.decrypt(stored)).isEqualTo(secret);
    }

    @Test
    void everyEndpointGetsADifferentSecret() throws Exception {
        String tenant = newTenant();

        String first = createEndpoint(tenant, "https://a.example.com").get("secret").asString();
        String second = createEndpoint(tenant, "https://b.example.com").get("secret").asString();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void badInputGivesProblemJsonWithFieldErrors() throws Exception {
        mvc.perform(post("/api/v1/endpoints").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", bearer(newTenant()))
                        .content("{\"url\":\"ftp://bad\",\"eventTypes\":[],\"maxConcurrency\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.errors.url").exists())
                .andExpect(jsonPath("$.errors.eventTypes").exists())
                .andExpect(jsonPath("$.errors.maxConcurrency").exists());
    }

    @Test
    void tooManyOrTooLongEventTypesAreRejected() throws Exception {
        String tooMany = "[" + "\"e\",".repeat(50) + "\"e\"]";
        String tooLong = "[\"" + "x".repeat(101) + "\"]";

        for (String eventTypes : new String[]{tooMany, tooLong}) {
            mvc.perform(post("/api/v1/endpoints").contentType(MediaType.APPLICATION_JSON)
                            .header("Authorization", bearer(newTenant()))
                            .content("{\"url\":\"https://a.com\",\"eventTypes\":" + eventTypes + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors").exists());
        }
    }

    @Test
    void brokenJsonIsBadRequest() throws Exception {
        mvc.perform(post("/api/v1/endpoints").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", bearer(newTenant())).content("{bad"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void theTenantComesFromTheKeyNotFromAnyHeader() throws Exception {
        String mine = newTenant();
        String other = newTenant();
        createEndpoint(other, "https://theirs.example.com");

        // my key + a header that names the OTHER tenant: the header must be ignored
        mvc.perform(get("/api/v1/endpoints")
                        .header("Authorization", bearer(mine))
                        .header("X-Tenant-Id", other))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    // ---------- read ----------

    @Test
    void getByIdNeverShowsTheSecret() throws Exception {
        String tenant = newTenant();
        String id = createEndpoint(tenant, "https://a.example.com").get("id").asString();

        mvc.perform(get("/api/v1/endpoints/" + id).header("Authorization", bearer(tenant)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("https://a.example.com"))
                .andExpect(jsonPath("$.secret").doesNotExist());
    }

    @Test
    void anotherTenantCannotReadMyEndpoint() throws Exception {
        String id = createEndpoint(newTenant(), "https://a.example.com").get("id").asString();

        mvc.perform(get("/api/v1/endpoints/" + id).header("Authorization", bearer(newTenant())))
                .andExpect(status().isNotFound());
    }

    @Test
    void listOnlyShowsTheTenantsOwnEndpointsWithoutSecrets() throws Exception {
        String mine = newTenant();
        createEndpoint(mine, "https://mine.example.com");
        createEndpoint(newTenant(), "https://theirs.example.com");

        mvc.perform(get("/api/v1/endpoints").header("Authorization", bearer(mine)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].url").value("https://mine.example.com"))
                .andExpect(jsonPath("$.items[0].secret").doesNotExist());
    }

    // ---------- pagination through the API ----------

    @Test
    void cursorPaginationWalksAllPagesWithoutRepeats() throws Exception {
        String tenant = newTenant();
        for (int i = 1; i <= 3; i++) {
            createEndpoint(tenant, "https://e" + i + ".example.com");
        }

        MvcResult firstPage = mvc.perform(get("/api/v1/endpoints?limit=2").header("Authorization", bearer(tenant)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty())
                .andReturn();
        JsonNode first = json(firstPage);
        String cursor = first.get("nextCursor").asString();

        MvcResult secondPage = mvc.perform(get("/api/v1/endpoints?limit=2&cursor=" + cursor).header("Authorization", bearer(tenant)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").isEmpty())
                .andReturn();
        JsonNode second = json(secondPage);

        assertThat(first.get("items").get(0).get("id").asString())
                .isNotEqualTo(second.get("items").get(0).get("id").asString());
        assertThat(first.get("items").get(1).get("id").asString())
                .isNotEqualTo(second.get("items").get(0).get("id").asString());
    }

    @Test
    void garbageCursorIsBadRequest() throws Exception {
        mvc.perform(get("/api/v1/endpoints?cursor=garbage!!").header("Authorization", bearer(newTenant())))
                .andExpect(status().isBadRequest());
    }

    @Test
    void limitIsKeptInsideTheAllowedRange() throws Exception {
        String tenant = newTenant();
        createEndpoint(tenant, "https://a.example.com");

        mvc.perform(get("/api/v1/endpoints?limit=0").header("Authorization", bearer(tenant)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));
        mvc.perform(get("/api/v1/endpoints?limit=100000").header("Authorization", bearer(tenant)))
                .andExpect(status().isOk());
    }

    // ---------- update ----------

    @Test
    void patchChangesOnlyTheSentFieldsAndIsSaved() throws Exception {
        String tenant = newTenant();
        String id = createEndpoint(tenant, "https://a.example.com").get("id").asString();

        mvc.perform(patch("/api/v1/endpoints/" + id).contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", bearer(tenant)).content("{\"maxConcurrency\":50}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.maxConcurrency").value(50))
                .andExpect(jsonPath("$.url").value("https://a.example.com"));

        assertThat(jdbc.queryForObject("SELECT max_concurrency FROM endpoint WHERE id = ?::uuid", Integer.class, id))
                .isEqualTo(50);
    }

    @Test
    void patchWithABadUrlIsRejectedAndNothingChanges() throws Exception {
        String tenant = newTenant();
        String id = createEndpoint(tenant, "https://a.example.com").get("id").asString();

        mvc.perform(patch("/api/v1/endpoints/" + id).contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", bearer(tenant)).content("{\"url\":\"ftp://x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.url").exists());

        assertThat(jdbc.queryForObject("SELECT url FROM endpoint WHERE id = ?::uuid", String.class, id))
                .isEqualTo("https://a.example.com");
    }

    @Test
    void anotherTenantCannotPatchMyEndpoint() throws Exception {
        String id = createEndpoint(newTenant(), "https://a.example.com").get("id").asString();

        mvc.perform(patch("/api/v1/endpoints/" + id).contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", bearer(newTenant())).content("{\"maxConcurrency\":5}"))
                .andExpect(status().isNotFound());

        assertThat(jdbc.queryForObject("SELECT max_concurrency FROM endpoint WHERE id = ?::uuid", Integer.class, id))
                .isEqualTo(20);
    }

    // ---------- delete ----------

    @Test
    void deleteRemovesTheRowThenGetIsNotFound() throws Exception {
        String tenant = newTenant();
        String id = createEndpoint(tenant, "https://a.example.com").get("id").asString();

        mvc.perform(delete("/api/v1/endpoints/" + id).header("Authorization", bearer(tenant)))
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint WHERE id = ?::uuid", Integer.class, id)).isZero();
        mvc.perform(get("/api/v1/endpoints/" + id).header("Authorization", bearer(tenant))).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/endpoints/" + id).header("Authorization", bearer(tenant))).andExpect(status().isNotFound());
    }

    @Test
    void anotherTenantCannotDeleteMyEndpoint() throws Exception {
        String id = createEndpoint(newTenant(), "https://a.example.com").get("id").asString();

        mvc.perform(delete("/api/v1/endpoints/" + id).header("Authorization", bearer(newTenant())))
                .andExpect(status().isNotFound());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint WHERE id = ?::uuid", Integer.class, id)).isEqualTo(1);
    }
}
