package com.pulseguard.backend.http;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.port.WebhookSender;
import com.pulseguard.backend.security.HmacSigner;
import com.pulseguard.backend.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SigningWebhookSenderTest {

    private static final String SECRET = "whsec_test_secret";
    private static final Instant NOW = Instant.ofEpochSecond(1731500000L);

    private final SecretCipher cipher = new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]));
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final AtomicReference<Map<String, String>> seenHeaders = new AtomicReference<>();
    private final DeliveryOutcome delegateResult = new DeliveryOutcome.Success(200, 5);
    private final WebhookSender delegate = (message, endpoint, headers) -> {
        seenHeaders.set(headers);
        return delegateResult;
    };
    private final SigningWebhookSender sender = new SigningWebhookSender(delegate, new HmacSigner(), cipher, clock);

    private DeliveryMessage message() {
        return DeliveryMessage.firstAttempt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "payment.succeeded", "{\"amount\":10}", NOW);
    }

    private Endpoint endpoint(byte[] secretEnc) {
        Endpoint endpoint = new Endpoint();
        endpoint.setUrl("http://localhost/hook");
        endpoint.setSecretEnc(secretEnc);
        return endpoint;
    }

    @Test
    void addsSignatureAndTimestampHeaders() {
        DeliveryOutcome outcome = sender.send(message(), endpoint(cipher.encrypt(SECRET)));

        assertThat(outcome).isSameAs(delegateResult);
        assertThat(seenHeaders.get())
                .containsEntry("X-PulseGuard-Timestamp", "1731500000")
                .containsEntry("X-PulseGuard-Signature",
                        "t=1731500000,v1=7d5468b5b5f9f73c47dd34180fe63295358200f9316deec983095f03429afeea");
    }

    @Test
    void keepsHeadersGivenByTheCaller() {
        sender.send(message(), endpoint(cipher.encrypt(SECRET)), Map.of("X-Custom", "1"));

        assertThat(seenHeaders.get()).containsEntry("X-Custom", "1").containsKey("X-PulseGuard-Signature");
    }

    @Test
    void undecryptableSecretIsPermanentAndNothingIsSent() {
        DeliveryOutcome outcome = sender.send(message(), endpoint(new byte[]{1, 2, 3}));

        assertThat(outcome).isInstanceOf(DeliveryOutcome.Permanent.class);
        assertThat(seenHeaders.get()).isNull();
    }
}
