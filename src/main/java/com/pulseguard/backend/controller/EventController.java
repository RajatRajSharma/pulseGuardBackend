package com.pulseguard.backend.controller;

import com.pulseguard.backend.dto.request.EventRequest;
import com.pulseguard.backend.dto.response.EventAccepted;
import com.pulseguard.backend.security.AuthContext;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/events")
public class EventController {

    @PostMapping
    public ResponseEntity<EventAccepted> ingest(
            @AuthenticationPrincipal AuthContext auth,                         // the tenant comes from the API key
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody EventRequest request) {
        EventAccepted accepted = new EventAccepted(UUID.randomUUID(), false);
        return ResponseEntity.accepted().body(accepted);   // 202
    }
}
