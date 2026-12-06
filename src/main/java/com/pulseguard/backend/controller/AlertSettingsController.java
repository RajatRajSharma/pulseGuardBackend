package com.pulseguard.backend.controller;

import com.pulseguard.backend.dto.request.UpdateAlertSettingsRequest;
import com.pulseguard.backend.dto.response.AlertSettingsResponse;
import com.pulseguard.backend.security.AuthContext;
import com.pulseguard.backend.service.AlertSettingsService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/alert-settings")
@RequiredArgsConstructor
public class AlertSettingsController {

    private final AlertSettingsService alertSettingsService;

    @GetMapping
    public AlertSettingsResponse get(@AuthenticationPrincipal AuthContext auth) {
        return alertSettingsService.get(auth.tenantId());
    }

    @PutMapping
    public AlertSettingsResponse put(@AuthenticationPrincipal AuthContext auth,
                                     @Valid @RequestBody UpdateAlertSettingsRequest request) {
        return alertSettingsService.put(auth.tenantId(), request);
    }
}
