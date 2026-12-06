package com.pulseguard.backend.service;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.dto.response.EndpointResponse;
import com.pulseguard.backend.dto.response.TestDeliveryResponse;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.exception.NotFoundException;
import com.pulseguard.backend.port.BreakerStore;
import com.pulseguard.backend.port.WebhookSender;
import com.pulseguard.backend.repository.EndpointRepository;
import com.pulseguard.backend.repository.TenantRepository;
import com.pulseguard.backend.security.SecretCipher;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The enable, disable and test operations of EndpointService, with every collaborator faked. */
class EndpointServiceStateTest {

    private final EndpointRepository repo = mock(EndpointRepository.class);
    private final EndpointMatcher matcher = mock(EndpointMatcher.class);
    private final WebhookSender sender = mock(WebhookSender.class);
    private final BreakerStore breaker = mock(BreakerStore.class);
    private final EndpointService service = new EndpointService(
            repo, mock(TenantRepository.class), mock(SecretCipher.class), matcher, sender, breaker);

    private final UUID tenant = UUID.randomUUID();
    private final Endpoint endpoint = endpointOf(tenant);

    private static Endpoint endpointOf(UUID tenantId) {
        Endpoint e = new Endpoint();
        e.setId(UUID.randomUUID());
        e.setTenantId(tenantId);
        e.setUrl("https://hooks.example.com/x");
        e.setEventTypes(List.of("payment.succeeded"));
        return e;
    }

    private void owned() {
        when(repo.findByIdAndTenantId(endpoint.getId(), tenant)).thenReturn(Optional.of(endpoint));
    }

    @Test
    void enableMakesAPausedEndpointActiveClearsTheBreakerAndTheMatchCache() {
        endpoint.setState(EndpointState.PAUSED_BY_BREAKER);
        owned();

        EndpointResponse response = service.enable(tenant, endpoint.getId());

        assertThat(response.state()).isEqualTo(EndpointState.ACTIVE);
        assertThat(endpoint.getState()).isEqualTo(EndpointState.ACTIVE);
        verify(breaker).reset(endpoint.getId());
        verify(matcher).invalidate(tenant);
    }

    @Test
    void enableAlsoSwitchesADisabledEndpointBackOn() {
        endpoint.setState(EndpointState.DISABLED);
        owned();

        assertThat(service.enable(tenant, endpoint.getId()).state()).isEqualTo(EndpointState.ACTIVE);
    }

    @Test
    void disableSwitchesTheEndpointOffAndClearsTheMatchCache() {
        owned();

        assertThat(service.disable(tenant, endpoint.getId()).state()).isEqualTo(EndpointState.DISABLED);
        verify(matcher).invalidate(tenant);
    }

    @Test
    void anotherTenantsEndpointLooksLikeItDoesNotExist() {
        UUID other = UUID.randomUUID();
        when(repo.findByIdAndTenantId(endpoint.getId(), other)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.enable(other, endpoint.getId())).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.disable(other, endpoint.getId())).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.test(other, endpoint.getId())).isInstanceOf(NotFoundException.class);

        verifyNoInteractions(sender, breaker);
        verify(matcher, never()).invalidate(any());
    }

    @Test
    void testSendsOneSignedTestEventAndReportsSuccess() {
        owned();
        when(sender.send(any(), any())).thenReturn(new DeliveryOutcome.Success(200, 12));

        TestDeliveryResponse response = service.test(tenant, endpoint.getId());

        assertThat(response).isEqualTo(new TestDeliveryResponse(true, 200, 12L, null));
        ArgumentCaptor<DeliveryMessage> sent = ArgumentCaptor.forClass(DeliveryMessage.class);
        verify(sender).send(sent.capture(), any());
        assertThat(sent.getValue().eventType()).isEqualTo("pulseguard.test");
        assertThat(sent.getValue().endpointId()).isEqualTo(endpoint.getId());
        assertThat(sent.getValue().tenantId()).isEqualTo(tenant);
        verifyNoInteractions(breaker);               // a test must not open or close the breaker
    }

    @Test
    void testReportsWhyItFailed() {
        owned();
        when(sender.send(any(), any())).thenReturn(new DeliveryOutcome.Retryable(503, "HTTP 503", null));

        assertThat(service.test(tenant, endpoint.getId())).isEqualTo(new TestDeliveryResponse(false, 503, null, "HTTP 503"));
    }

    @Test
    void testOfABlockedTargetSaysSoAndHasNoStatus() {
        owned();
        when(sender.send(any(), any())).thenReturn(new DeliveryOutcome.Permanent(0, "blocked: target address is not allowed (loopback)"));

        TestDeliveryResponse response = service.test(tenant, endpoint.getId());

        assertThat(response.delivered()).isFalse();
        assertThat(response.httpStatus()).isNull();
        assertThat(response.error()).startsWith("blocked:");
    }
}
