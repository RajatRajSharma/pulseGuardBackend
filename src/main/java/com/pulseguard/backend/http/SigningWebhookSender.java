package com.pulseguard.backend.http;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.port.WebhookSender;
import com.pulseguard.backend.security.HmacSigner;
import com.pulseguard.backend.security.SecretCipher;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

/** Adds the signature headers, then passes the request on to the wrapped sender. */
public class SigningWebhookSender implements WebhookSender {

    static final String SIGNATURE_HEADER = "X-PulseGuard-Signature";
    static final String TIMESTAMP_HEADER = "X-PulseGuard-Timestamp";

    private final WebhookSender delegate;
    private final HmacSigner signer;
    private final SecretCipher cipher;
    private final Clock clock;

    public SigningWebhookSender(WebhookSender delegate, HmacSigner signer, SecretCipher cipher, Clock clock) {
        this.delegate = delegate;
        this.signer = signer;
        this.cipher = cipher;
        this.clock = clock;
    }

    @Override
    public DeliveryOutcome send(DeliveryMessage message, Endpoint endpoint, Map<String, String> extraHeaders) {
        String secret;
        try {
            secret = cipher.decrypt(endpoint.getSecretEnc());
        } catch (RuntimeException e) {
            // A secret that cannot be decrypted will not decrypt on a retry either.
            return new DeliveryOutcome.Permanent(0, "cannot decrypt endpoint secret");
        }
        // The timestamp is taken at send time, so every retry is signed with a fresh one.
        long timestamp = clock.instant().getEpochSecond();

        Map<String, String> headers = new HashMap<>(extraHeaders);
        headers.put(TIMESTAMP_HEADER, String.valueOf(timestamp));
        headers.put(SIGNATURE_HEADER, signer.header(secret, timestamp, message.payloadJson()));
        return delegate.send(message, endpoint, headers);
    }
}
