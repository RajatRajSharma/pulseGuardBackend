package com.pulseguard.backend.controller;

import com.pulseguard.backend.dto.request.EventRequest;
import com.pulseguard.backend.dto.response.EventAccepted;
import com.pulseguard.backend.security.AuthContext;
import com.pulseguard.backend.service.IngestEventService;
import com.pulseguard.backend.service.IngestResult;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/events")
@RequiredArgsConstructor
public class EventController {

    private final IngestEventService ingestEventService;

    @PostMapping
    public ResponseEntity<EventAccepted> ingest(
            @AuthenticationPrincipal AuthContext auth,                         // the tenant comes from the API key
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody EventRequest request) {   // a malformed body is rejected before it uses any quota

        IngestResult result = ingestEventService.ingest(auth, request, idempotencyKey);

        // 200 = we had already accepted this Idempotency-Key. 202 = a new event was accepted.
        HttpStatus status = result.event().duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status)
                .header("X-RateLimit-Remaining", String.valueOf(result.rateLimitRemaining()))
                .body(result.event());
    }
}
