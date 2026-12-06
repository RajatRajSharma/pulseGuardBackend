package com.pulseguard.backend.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;

/**
 * Receiver-side check of the {@code X-PulseGuard-Signature} header. PulseGuard does not call this on
 * delivery; it is an example for webhook receivers (see docs/webhook_verification.md) and is tested here
 * so the example is known to match what {@link HmacSigner} produces.
 */
public final class SignatureVerifier {

    private final HmacSigner signer = new HmacSigner();

    /**
     * @param header    value of {@code X-PulseGuard-Signature}, e.g. {@code t=1731500000,v1=ab12...}
     * @param body      the raw request body, exactly as received (not parsed and re-written)
     * @param tolerance how far the header timestamp may differ from {@code now}; rejects replayed requests
     * @return true only if the header is well formed, the timestamp is within tolerance and the signature matches
     */
    public boolean verify(String header, String body, String secret, Instant now, Duration tolerance) {
        if (header == null) {
            return false;
        }
        Long timestamp = null;
        String signature = null;
        for (String part : header.split(",")) {
            String[] pair = part.trim().split("=", 2);
            if (pair.length != 2) {
                continue;
            }
            if (pair[0].equals("t")) {
                try {
                    timestamp = Long.parseLong(pair[1]);
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (pair[0].equals("v1")) {
                signature = pair[1];
            }
        }
        if (timestamp == null || signature == null) {
            return false;
        }
        // Too old (replay) or too far in the future (clock problem): reject both.
        long ageSeconds = Math.abs(now.getEpochSecond() - timestamp);
        if (ageSeconds > tolerance.toSeconds()) {
            return false;
        }
        byte[] expected = signer.sign(secret, timestamp, body).getBytes(StandardCharsets.UTF_8);
        // isEqual takes the same time wherever the bytes differ, so timing cannot reveal the signature.
        return MessageDigest.isEqual(expected, signature.getBytes(StandardCharsets.UTF_8));
    }
}
