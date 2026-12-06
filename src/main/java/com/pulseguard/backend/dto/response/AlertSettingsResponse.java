package com.pulseguard.backend.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pulseguard.backend.entity.AlertSettings;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record AlertSettingsResponse(boolean enabled, String email, boolean onDeadLetter, boolean onEndpointPaused) {

    /** What a tenant that never saved settings sees: alerts are off. */
    public static AlertSettingsResponse defaults() {
        return new AlertSettingsResponse(false, null, true, true);
    }

    public static AlertSettingsResponse from(AlertSettings s) {
        return new AlertSettingsResponse(s.isEnabled(), s.getEmail(), s.isOnDeadLetter(), s.isOnEndpointPaused());
    }
}
