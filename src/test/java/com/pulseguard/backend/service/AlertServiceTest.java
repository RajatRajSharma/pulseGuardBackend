package com.pulseguard.backend.service;

import com.pulseguard.backend.entity.AlertSettings;
import com.pulseguard.backend.port.AlertNotifier;
import com.pulseguard.backend.repository.AlertSettingsRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AlertServiceTest {

    private final AlertSettingsRepository settings = mock(AlertSettingsRepository.class);
    private final AlertNotifier notifier = mock(AlertNotifier.class);
    private final AlertService service = new AlertService(settings, notifier, Duration.ofMinutes(5));

    private final UUID tenant = UUID.randomUUID();
    private final UUID endpoint = UUID.randomUUID();

    private AlertSettings configured(boolean enabled, String email, boolean onDeadLetter, boolean onPaused) {
        AlertSettings s = new AlertSettings();
        s.setTenantId(tenant);
        s.setEnabled(enabled);
        s.setEmail(email);
        s.setOnDeadLetter(onDeadLetter);
        s.setOnEndpointPaused(onPaused);
        return s;
    }

    @Test
    void aDeadLetteredDeliveryAlertsTheConfiguredEmail() {
        when(settings.findById(tenant)).thenReturn(Optional.of(configured(true, "ops@bank.example", true, true)));
        UUID delivery = UUID.randomUUID();

        service.deliveryDeadLettered(tenant, endpoint, delivery, "HTTP 404");

        ArgumentCaptor<AlertNotifier.Alert> sent = ArgumentCaptor.forClass(AlertNotifier.Alert.class);
        verify(notifier).notify(sent.capture());
        assertThat(sent.getValue().kind()).isEqualTo(AlertNotifier.Kind.DELIVERY_DEAD_LETTERED);
        assertThat(sent.getValue().email()).isEqualTo("ops@bank.example");
        assertThat(sent.getValue().tenantId()).isEqualTo(tenant);
        assertThat(sent.getValue().endpointId()).isEqualTo(endpoint);
        assertThat(sent.getValue().deliveryId()).isEqualTo(delivery);
        assertThat(sent.getValue().message()).contains("HTTP 404");
    }

    @Test
    void aPausedEndpointAlertsTheConfiguredEmail() {
        when(settings.findById(tenant)).thenReturn(Optional.of(configured(true, "ops@bank.example", true, true)));

        service.endpointPaused(tenant, endpoint);

        ArgumentCaptor<AlertNotifier.Alert> sent = ArgumentCaptor.forClass(AlertNotifier.Alert.class);
        verify(notifier).notify(sent.capture());
        assertThat(sent.getValue().kind()).isEqualTo(AlertNotifier.Kind.ENDPOINT_PAUSED);
        assertThat(sent.getValue().deliveryId()).isNull();
    }

    @Test
    void noSettingsMeansNoAlerts() {
        when(settings.findById(tenant)).thenReturn(Optional.empty());

        service.deliveryDeadLettered(tenant, endpoint, UUID.randomUUID(), "x");
        service.endpointPaused(tenant, endpoint);

        verifyNoInteractions(notifier);
    }

    @Test
    void disabledAlertsSendNothing() {
        when(settings.findById(tenant)).thenReturn(Optional.of(configured(false, "ops@bank.example", true, true)));

        service.deliveryDeadLettered(tenant, endpoint, UUID.randomUUID(), "x");

        verifyNoInteractions(notifier);
    }

    @Test
    void eachTriggerCanBeSwitchedOffOnItsOwn() {
        when(settings.findById(tenant)).thenReturn(Optional.of(configured(true, "ops@bank.example", false, true)));

        service.deliveryDeadLettered(tenant, endpoint, UUID.randomUUID(), "x");     // switched off
        service.endpointPaused(tenant, endpoint);                                   // still on

        ArgumentCaptor<AlertNotifier.Alert> sent = ArgumentCaptor.forClass(AlertNotifier.Alert.class);
        verify(notifier, times(1)).notify(sent.capture());
        assertThat(sent.getValue().kind()).isEqualTo(AlertNotifier.Kind.ENDPOINT_PAUSED);
    }

    @Test
    void withoutAnEmailThereIsNobodyToTell() {
        when(settings.findById(tenant)).thenReturn(Optional.of(configured(true, null, true, true)));

        service.endpointPaused(tenant, endpoint);

        verify(notifier, never()).notify(any());
    }

    @Test
    void aStormOfFailuresOfOneEndpointRaisesOneAlertAndOneDatabaseRead() {
        when(settings.findById(tenant)).thenReturn(Optional.of(configured(true, "ops@bank.example", true, true)));

        for (int i = 0; i < 1000; i++) {
            service.deliveryDeadLettered(tenant, endpoint, UUID.randomUUID(), "HTTP 503");
        }

        verify(notifier, times(1)).notify(any());
        verify(settings, times(1)).findById(tenant);
    }

    @Test
    void anotherEndpointAnotherKindAndAnotherTenantAreNotSilencedByTheCooldown() {
        UUID otherTenant = UUID.randomUUID();
        when(settings.findById(any())).thenReturn(Optional.of(configured(true, "ops@bank.example", true, true)));

        service.deliveryDeadLettered(tenant, endpoint, UUID.randomUUID(), "x");
        service.deliveryDeadLettered(tenant, UUID.randomUUID(), UUID.randomUUID(), "x");   // another endpoint
        service.endpointPaused(tenant, endpoint);                                          // another kind
        service.deliveryDeadLettered(otherTenant, endpoint, UUID.randomUUID(), "x");       // another tenant

        verify(notifier, times(4)).notify(any());
    }

    @Test
    void whenTheCooldownIsOverTheNextFailureAlertsAgain() throws InterruptedException {
        AlertService quick = new AlertService(settings, notifier, Duration.ofMillis(50));
        when(settings.findById(tenant)).thenReturn(Optional.of(configured(true, "ops@bank.example", true, true)));

        quick.endpointPaused(tenant, endpoint);
        Thread.sleep(150);
        quick.endpointPaused(tenant, endpoint);

        verify(notifier, times(2)).notify(any());
    }
}
