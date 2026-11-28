package com.pulseguard.backend.api;

import com.pulseguard.backend.support.AbstractApiTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EventApiTest extends AbstractApiTest {

    private static final String EVENTS = "/api/v1/events";

    private MockHttpServletRequestBuilder send(String auth, String body) {
        MockHttpServletRequestBuilder request = post(EVENTS).contentType(MediaType.APPLICATION_JSON).content(body);
        return auth == null ? request : request.header("Authorization", auth);
    }

    @Test
    void validEventIsAcceptedWith202() throws Exception {
        mvc.perform(send(bearer(newTenant()), "{\"type\":\"payment.succeeded\",\"payload\":{\"amount\":100}}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.eventId").isNotEmpty())
                .andExpect(jsonPath("$.duplicate").value(false));
    }

    private static final String BODY = "{\"type\":\"a.b\",\"payload\":{}}";

    private String tenantWithLimit(int perMinute) {
        String tenant = newTenant();
        jdbc.update("UPDATE tenant SET rate_per_minute = ? WHERE id = ?::uuid", perMinute, tenant);
        return tenant;
    }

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

        org.assertj.core.api.Assertions.assertThat(Integer.parseInt(retryAfter)).isBetween(1, 60);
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
    void idempotencyKeyHeaderIsAccepted() throws Exception {
        mvc.perform(send(bearer(newTenant()), "{\"type\":\"a.b\",\"payload\":{}}").header("Idempotency-Key", "abc-123"))
                .andExpect(status().isAccepted());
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
        mvc.perform(send(null, "{\"type\":\"a.b\",\"payload\":{}}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void adminLoginCannotSendEvents() throws Exception {
        mvc.perform(send(admin(), "{\"type\":\"a.b\",\"payload\":{}}"))
                .andExpect(status().isForbidden());
    }
}
