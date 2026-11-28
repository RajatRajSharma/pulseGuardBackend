package com.pulseguard.backend.controller;

import com.pulseguard.backend.dto.request.EventRequest;
import com.pulseguard.backend.dto.response.EventAccepted;
import com.pulseguard.backend.exception.RateLimitedException;
import com.pulseguard.backend.port.RateLimitDecision;
import com.pulseguard.backend.port.RateLimiter;
import com.pulseguard.backend.security.AuthContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/events")
@RequiredArgsConstructor
public class EventController {

    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);

    private final RateLimiter rateLimiter;

    @PostMapping
    public ResponseEntity<EventAccepted> ingest(
            @AuthenticationPrincipal AuthContext auth,                         // the tenant comes from the API key
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody EventRequest request) {   // a malformed body is rejected before it uses any quota

        // 1. Count this request against the tenant's per-minute budget. Over the limit -> 429.
        RateLimitDecision limit = rateLimiter.tryAcquire(auth.tenantId(), auth.ratePerMinute(), RATE_LIMIT_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitedException(limit.retryAfter());
        }

        // 2. Accepted: tell the client how much budget is left in this window.
        EventAccepted accepted = new EventAccepted(UUID.randomUUID(), false);
        return ResponseEntity.accepted()
                .header("X-RateLimit-Remaining", String.valueOf(limit.remaining()))
                .body(accepted);   // 202
    }
}
