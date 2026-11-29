package com.pulseguard.backend.api;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.port.IdempotencyStore;
import com.pulseguard.backend.support.AbstractApiTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EventApiTest extends AbstractApiTest {

    private static final String EVENTS = "/api/v1/events";
    private static final String BODY = "{\"type\":\"a.b\",\"payload\":{}}";

    @Autowired IdempotencyStore idempotency;

    // ---------- helpers ----------

    private MockHttpServletRequestBuilder send(String auth, String body) {
        MockHttpServletRequestBuilder request = post(EVENTS).contentType(MediaType.APPLICATION_JSON).content(body);
        return auth == null ? request : request.header("Authorization", auth);
    }

    private String event(String type) {
        return "{\"type\":\"" + type + "\",\"payload\":{\"amount\":100}}";
    }

    private String tenantWithLimit(int perMinute) {
        String tenant = newTenant();
        jdbc.update("UPDATE tenant SET rate_per_minute = ? WHERE id = ?::uuid", perMinute, tenant);
        return tenant;
    }

    private String createEndpoint(String auth, String... eventTypes) throws Exception {
        String types = Arrays.stream(eventTypes).map(t -> "\"" + t + "\"").collect(Collectors.joining(","));
        MvcResult result = mvc.perform(post("/api/v1/endpoints").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", auth)
                        .content("{\"url\":\"https://example.com/hook\",\"eventTypes\":[" + types + "]}"))
                .andExpect(status().isCreated())
                .andReturn();
        return json(result).get("id").asString();
    }

    // ---------- accepting events ----------

    @Test
    void validEventIsAcceptedWith202() throws Exception {
        mvc.perform(send(bearer(newTenant()), event("payment.succeeded")))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.eventId").isNotEmpty())
                .andExpect(jsonPath("$.duplicate").value(false));
    }

    @Test
    void missingTypeIsBadRequest() throws Exception {
        mvc.perform(send(bearer(newTenant()), "{\"payload\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.type").exists());
    }

    @Test
    void missingPayloadIsBadRequest() throws Exception {
        mvc.perform(send(bearer(newTenant()), "{\"type\":\"a.b\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.payload").exists());
    }

    @Test
    void brokenJsonIsBadRequest() throws Exception {
        mvc.perform(send(bearer(newTenant()), "{not json"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void noApiKeyIsUnauthorized() throws Exception {
        mvc.perform(send(null, BODY))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void adminLoginCannotSendEvents() throws Exception {
        mvc.perform(send(admin(), BODY))
                .andExpect(status().isForbidden());
    }

    // ---------- fan-out to endpoints ----------

    @Test
    void everyMatchingActiveEndpointGetsOneMessageKeyedByItsId() throws Exception {
        String tenant = newTenant();
        String key = bearer(tenant);
        String first = createEndpoint(key, "payment.succeeded");
        String second = createEndpoint(key, "payment.succeeded", "payment.failed");
        createEndpoint(key, "refund.created");   // subscribed to something else

        MvcResult result = mvc.perform(send(key, event("payment.succeeded"))).andExpect(status().isAccepted()).andReturn();
        String eventId = json(result).get("eventId").asString();

        List<DeliveryMessage> messages = publisher.messages();
        assertThat(messages).extracting(m -> m.endpointId().toString()).containsExactlyInAnyOrder(first, second);
        assertThat(messages).allSatisfy(m -> {
            assertThat(m.eventId().toString()).isEqualTo(eventId);
            assertThat(m.tenantId().toString()).isEqualTo(tenant);
            assertThat(m.eventType()).isEqualTo("payment.succeeded");
            assertThat(m.payloadJson()).isEqualTo("{\"amount\":100}");
            assertThat(m.attempt()).isEqualTo(1);
            assertThat(m.schemaVersion()).isEqualTo(DeliveryMessage.CURRENT_SCHEMA_VERSION);
        });
        assertThat(messages).extracting(DeliveryMessage::deliveryId).doesNotHaveDuplicates();
    }

    @Test
    void eventWithNoMatchingEndpointIsStillAcceptedAndNothingIsPublished() throws Exception {
        String key = bearer(newTenant());
        createEndpoint(key, "refund.created");

        mvc.perform(send(key, event("payment.succeeded"))).andExpect(status().isAccepted());

        assertThat(publisher.messages()).isEmpty();
    }

    @Test
    void anotherTenantsEndpointsNeverReceiveMyEvent() throws Exception {
        String other = bearer(newTenant());
        createEndpoint(other, "payment.succeeded");

        mvc.perform(send(bearer(newTenant()), event("payment.succeeded"))).andExpect(status().isAccepted());

        assertThat(publisher.messages()).isEmpty();
    }

    @Test
    void aNewEndpointIsUsedByTheNextEventEvenThoughMatchesAreCached() throws Exception {
        String key = bearer(newTenant());
        mvc.perform(send(key, event("payment.succeeded"))).andExpect(status().isAccepted());   // caches "no endpoints"
        assertThat(publisher.messages()).isEmpty();

        createEndpoint(key, "payment.succeeded");

        mvc.perform(send(key, event("payment.succeeded"))).andExpect(status().isAccepted());
        assertThat(publisher.messages()).hasSize(1);
    }

    @Test
    void changingOrDeletingAnEndpointIsSeenByTheNextEvent() throws Exception {
        String key = bearer(newTenant());
        String endpointId = createEndpoint(key, "payment.succeeded");
        mvc.perform(send(key, event("payment.succeeded"))).andExpect(status().isAccepted());
        assertThat(publisher.messages()).hasSize(1);

        mvc.perform(patch("/api/v1/endpoints/" + endpointId).contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", key).content("{\"eventTypes\":[\"refund.created\"]}"))
                .andExpect(status().isOk());
        mvc.perform(send(key, event("payment.succeeded"))).andExpect(status().isAccepted());
        assertThat(publisher.messages()).hasSize(1);   // no new message: it no longer listens to this type

        mvc.perform(delete("/api/v1/endpoints/" + endpointId).header("Authorization", key)).andExpect(status().isNoContent());
        mvc.perform(send(key, event("refund.created"))).andExpect(status().isAccepted());
        assertThat(publisher.messages()).hasSize(1);   // deleted: nothing published
    }

    // ---------- idempotency ----------

    @Test
    void sameIdempotencyKeyTwiceGivesTheOriginalEventAndPublishesOnce() throws Exception {
        String key = bearer(newTenant());
        createEndpoint(key, "payment.succeeded");

        MvcResult first = mvc.perform(send(key, event("payment.succeeded")).header("Idempotency-Key", "pay-1"))
                .andExpect(status().isAccepted()).andReturn();
        MvcResult second = mvc.perform(send(key, event("payment.succeeded")).header("Idempotency-Key", "pay-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true))
                .andReturn();

        assertThat(json(second).get("eventId").asString()).isEqualTo(json(first).get("eventId").asString());
        assertThat(publisher.messages()).hasSize(1);
    }

    @Test
    void sameKeyWhileTheFirstRequestIsStillRunningGives409() throws Exception {
        String tenant = newTenant();
        idempotency.begin(UUID.fromString(tenant), "busy");   // pretend another request holds the key

        mvc.perform(send(bearer(tenant), BODY).header("Idempotency-Key", "busy"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("Conflict"));
    }

    @Test
    void whenKafkaFailsTheAnswerIs503AndTheSameKeyCanBeRetried() throws Exception {
        String key = bearer(newTenant());
        createEndpoint(key, "payment.succeeded");

        publisher.failFromNowOn(true);
        mvc.perform(send(key, event("payment.succeeded")).header("Idempotency-Key", "retry-me"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));

        publisher.failFromNowOn(false);
        mvc.perform(send(key, event("payment.succeeded")).header("Idempotency-Key", "retry-me"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.duplicate").value(false));
        assertThat(publisher.messages()).hasSize(1);
    }

    @Test
    void idempotencyKeyLongerThan255CharactersIsBadRequest() throws Exception {
        mvc.perform(send(bearer(newTenant()), BODY).header("Idempotency-Key", "k".repeat(256)))
                .andExpect(status().isBadRequest());
    }

    // ---------- rate limit ----------

    @Test
    void acceptedEventsShowTheRemainingBudgetInAHeader() throws Exception {
        String key = bearer(tenantWithLimit(3));

        mvc.perform(send(key, BODY)).andExpect(status().isAccepted()).andExpect(header().string("X-RateLimit-Remaining", "2"));
        mvc.perform(send(key, BODY)).andExpect(status().isAccepted()).andExpect(header().string("X-RateLimit-Remaining", "1"));
        mvc.perform(send(key, BODY)).andExpect(status().isAccepted()).andExpect(header().string("X-RateLimit-Remaining", "0"));
    }

    @Test
    void overTheLimitGives429WithRetryAfterAndRemainingZero() throws Exception {
        String key = bearer(tenantWithLimit(2));
        mvc.perform(send(key, BODY)).andExpect(status().isAccepted());
        mvc.perform(send(key, BODY)).andExpect(status().isAccepted());

        mvc.perform(send(key, BODY))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.title").value("Too many requests"));
    }

    @Test
    void retryAfterIsWholeSecondsBetween1And60() throws Exception {
        String key = bearer(tenantWithLimit(1));
        mvc.perform(send(key, BODY)).andExpect(status().isAccepted());

        String retryAfter = mvc.perform(send(key, BODY)).andExpect(status().isTooManyRequests())
                .andReturn().getResponse().getHeader("Retry-After");

        assertThat(Integer.parseInt(retryAfter)).isBetween(1, 60);
    }

    @Test
    void oneTenantHittingItsLimitDoesNotAffectAnother() throws Exception {
        String busy = bearer(tenantWithLimit(1));
        String quiet = bearer(tenantWithLimit(1));
        mvc.perform(send(busy, BODY)).andExpect(status().isAccepted());

        mvc.perform(send(busy, BODY)).andExpect(status().isTooManyRequests());
        mvc.perform(send(quiet, BODY)).andExpect(status().isAccepted());
    }

    @Test
    void invalidEventsDoNotUseUpTheBudget() throws Exception {
        String key = bearer(tenantWithLimit(1));

        mvc.perform(send(key, "{\"payload\":{}}")).andExpect(status().isBadRequest());

        mvc.perform(send(key, BODY)).andExpect(status().isAccepted());
    }

    @Test
    void aBlockedEventIsNeverPublished() throws Exception {
        String key = bearer(tenantWithLimit(1));
        createEndpoint(key, "a.b");
        mvc.perform(send(key, BODY)).andExpect(status().isAccepted());

        mvc.perform(send(key, BODY)).andExpect(status().isTooManyRequests());

        assertThat(publisher.messages()).hasSize(1);
    }
}
