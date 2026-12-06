package com.pulseguard.backend.service;

import com.pulseguard.backend.dto.request.UpdateAlertSettingsRequest;
import com.pulseguard.backend.dto.response.AlertSettingsResponse;
import com.pulseguard.backend.entity.AlertSettings;
import com.pulseguard.backend.exception.BadRequestException;
import com.pulseguard.backend.exception.NotFoundException;
import com.pulseguard.backend.repository.AlertSettingsRepository;
import com.pulseguard.backend.repository.TenantRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AlertSettingsServiceTest {

    private final AlertSettingsRepository repo = mock(AlertSettingsRepository.class);
    private final TenantRepository tenants = mock(TenantRepository.class);
    private final AlertSettingsService service = new AlertSettingsService(repo, tenants);
    private final UUID tenant = UUID.randomUUID();

    @Test
    void aTenantThatNeverSavedSettingsSeesAlertsOff() {
        when(repo.findById(tenant)).thenReturn(Optional.empty());

        assertThat(service.get(tenant)).isEqualTo(new AlertSettingsResponse(false, null, true, true));
    }

    @Test
    void putCreatesTheRowForTheTenantFromTheAuthenticatedKey() {
        when(tenants.existsById(tenant)).thenReturn(true);
        when(repo.findById(tenant)).thenReturn(Optional.empty());
        when(repo.save(any())).thenAnswer(call -> call.getArgument(0));

        AlertSettingsResponse response = service.put(tenant,
                new UpdateAlertSettingsRequest(true, "  ops@bank.example ", false, null));

        ArgumentCaptor<AlertSettings> saved = ArgumentCaptor.forClass(AlertSettings.class);
        verify(repo).save(saved.capture());
        assertThat(saved.getValue().getTenantId()).isEqualTo(tenant);
        assertThat(response).isEqualTo(new AlertSettingsResponse(true, "ops@bank.example", false, true));   // null flag = default true
    }

    @Test
    void putChangesTheExistingRowInsteadOfCreatingASecondOne() {
        AlertSettings existing = new AlertSettings();
        existing.setTenantId(tenant);
        existing.setEnabled(true);
        existing.setEmail("old@bank.example");
        when(tenants.existsById(tenant)).thenReturn(true);
        when(repo.findById(tenant)).thenReturn(Optional.of(existing));
        when(repo.save(any())).thenAnswer(call -> call.getArgument(0));

        service.put(tenant, new UpdateAlertSettingsRequest(false, null, null, null));

        assertThat(existing.isEnabled()).isFalse();
        assertThat(existing.getEmail()).isNull();
    }

    @Test
    void enablingAlertsNeedsAnEmail() {
        for (String email : new String[]{null, "", "   "}) {
            assertThatThrownBy(() -> service.put(tenant, new UpdateAlertSettingsRequest(true, email, null, null)))
                    .isInstanceOf(BadRequestException.class);
        }
        verify(repo, never()).save(any());
    }

    @Test
    void anUnknownTenantIsRefused() {
        when(tenants.existsById(tenant)).thenReturn(false);

        assertThatThrownBy(() -> service.put(tenant, new UpdateAlertSettingsRequest(false, null, null, null)))
                .isInstanceOf(NotFoundException.class);
    }
}
