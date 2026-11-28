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
