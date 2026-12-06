package com.pulseguard.backend.controller;

import com.pulseguard.backend.dto.request.CreateEndpointRequest;
import com.pulseguard.backend.dto.request.UpdateEndpointRequest;
import com.pulseguard.backend.dto.response.EndpointResponse;
import com.pulseguard.backend.dto.response.PageResponse;
import com.pulseguard.backend.dto.response.TestDeliveryResponse;
import com.pulseguard.backend.security.AuthContext;
import com.pulseguard.backend.service.EndpointService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/endpoints")
@RequiredArgsConstructor
public class EndpointController {
    private final EndpointService endpointService;

    @PostMapping
    public ResponseEntity<EndpointResponse> create(
            @AuthenticationPrincipal AuthContext auth,                // the tenant comes from the API key, never from the request
            @Valid @RequestBody CreateEndpointRequest request) {   // @Valid runs the DTO annotations
        EndpointResponse created = endpointService.create(auth.tenantId(), request);
        return ResponseEntity
                .created(URI.create("/api/v1/endpoints/" + created.id()))   // 201 + Location header
                .body(created);
    }

    @GetMapping
    public PageResponse<EndpointResponse> list(@AuthenticationPrincipal AuthContext auth,
                                               @RequestParam(defaultValue = "50") int limit,
                                               @RequestParam(required = false) String cursor) {
        return endpointService.list(auth.tenantId(), limit, cursor);
    }

    @GetMapping("/{id}")
    public EndpointResponse get(@AuthenticationPrincipal AuthContext auth,
                                @PathVariable UUID id) {
        return endpointService.get(auth.tenantId(), id);
    }

    @PatchMapping("/{id}")
    public EndpointResponse update(@AuthenticationPrincipal AuthContext auth,
                                   @PathVariable UUID id,
                                   @Valid @RequestBody UpdateEndpointRequest request) {
        return endpointService.update(auth.tenantId(), id, request);
    }

    @PostMapping("/{id}/enable")
    public EndpointResponse enable(@AuthenticationPrincipal AuthContext auth, @PathVariable UUID id) {
        return endpointService.enable(auth.tenantId(), id);
    }

    @PostMapping("/{id}/disable")
    public EndpointResponse disable(@AuthenticationPrincipal AuthContext auth, @PathVariable UUID id) {
        return endpointService.disable(auth.tenantId(), id);
    }

    @PostMapping("/{id}/test")
    public TestDeliveryResponse test(@AuthenticationPrincipal AuthContext auth, @PathVariable UUID id) {
        return endpointService.test(auth.tenantId(), id);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal AuthContext auth,
                                       @PathVariable UUID id) {
        endpointService.delete(auth.tenantId(), id);
        return ResponseEntity.noContent().build();   // 204, no body
    }

}
