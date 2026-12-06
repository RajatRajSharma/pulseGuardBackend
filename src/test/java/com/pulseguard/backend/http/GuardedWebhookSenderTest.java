package com.pulseguard.backend.http;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.port.WebhookSender;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GuardedWebhookSenderTest {

    private final WebhookSender delegate = mock(WebhookSender.class);
    private final GuardedWebhookSender sender = new GuardedWebhookSender(delegate, new SsrfGuard(false));
    private final DeliveryMessage message = DeliveryMessage.firstAttempt(UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), "payment.succeeded", "{}", Instant.now());

    private Endpoint endpointAt(String url) {
        Endpoint endpoint = new Endpoint();
        endpoint.setId(UUID.randomUUID());
        endpoint.setUrl(url);
        return endpoint;
    }

    @Test
    void aSafeTargetIsPassedToTheRealSender() {
        Endpoint endpoint = endpointAt("https://8.8.8.8/hook");
        DeliveryOutcome ok = new DeliveryOutcome.Success(200, 5);
        when(delegate.send(message, endpoint, Map.of("X-A", "b"))).thenReturn(ok);

        assertThat(sender.send(message, endpoint, Map.of("X-A", "b"))).isEqualTo(ok);
    }

    @Test
    void aBlockedTargetIsAPermanentFailureAndNothingIsSent() {
        DeliveryOutcome outcome = sender.send(message, endpointAt("http://169.254.169.254/latest/meta-data/"));

        assertThat(outcome).isInstanceOf(DeliveryOutcome.Permanent.class);
        assertThat(((DeliveryOutcome.Permanent) outcome).reason()).startsWith("blocked:");
        verifyNoInteractions(delegate);
    }

    @Test
    void anUrlThatCannotBeParsedIsAPermanentFailure() {
        DeliveryOutcome outcome = sender.send(message, endpointAt("http://exa mple.com/hook"));

        assertThat(outcome).isEqualTo(new DeliveryOutcome.Permanent(0, "invalid url"));
        verifyNoInteractions(delegate);
    }

    @Test
    void everyBlockedAttemptIsCheckedBeforeTheSecretIsUsed() {
        // The guard is the outermost wrapper, so a blocked target never reaches the signing sender that decrypts the secret.
        sender.send(message, endpointAt("http://127.0.0.1/hook"));

        verify(delegate, org.mockito.Mockito.never()).send(any(), any(), any());
    }
}
