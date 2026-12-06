package com.pulseguard.backend.controller;

import com.pulseguard.backend.dto.request.BulkReplayRequest;
import com.pulseguard.backend.dto.response.BulkReplayResponse;
import com.pulseguard.backend.dto.response.ReplayResponse;
import com.pulseguard.backend.exception.BadRequestException;
import com.pulseguard.backend.security.AuthContext;
import com.pulseguard.backend.service.ReplayService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/deliveries")
@RequiredArgsConstructor
public class DeliveryController {

    private static final int MAX_KEY_LENGTH = 128;
    private static final int DEFAULT_BULK = 500;

    private final ReplayService replayService;

    /** Sends one failed (DLQ) delivery again. 202: it is queued, not delivered yet. */
    @PostMapping("/{id}/replay")
    public ResponseEntity<ReplayResponse> replay(@AuthenticationPrincipal AuthContext auth,
                                                 @PathVariable UUID id,
                                                 @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        if (idempotencyKey != null && (idempotencyKey.isBlank() || idempotencyKey.length() > MAX_KEY_LENGTH)) {
            throw new BadRequestException("Idempotency-Key must be 1 to " + MAX_KEY_LENGTH + " characters");
        }
        ReplayService.Replayed replayed = replayService.replay(auth.tenantId(), auth.apiKeyId().toString(), id, idempotencyKey);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(new ReplayResponse(replayed.replayOf(), replayed.deliveryId()));
    }

    /** Sends the failed (DLQ) deliveries of one endpoint again, for example after the receiver was fixed. */
    @PostMapping("/replay")
    public ResponseEntity<BulkReplayResponse> replayAll(@AuthenticationPrincipal AuthContext auth,
                                                        @Valid @RequestBody BulkReplayRequest request) {
        int limit = request.limit() == null ? DEFAULT_BULK : request.limit();
        ReplayService.BulkResult result = replayService.replayAll(
                auth.tenantId(), auth.apiKeyId().toString(), request.endpointId(), limit);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new BulkReplayResponse(result.bulkId(), result.replayed(), result.failed(), result.more()));
    }
}
