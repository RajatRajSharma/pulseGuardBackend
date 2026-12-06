package com.pulseguard.backend.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

/**
 * Signs webhook bodies with HMAC-SHA256. The receiver repeats the same calculation with the shared
 * secret and compares, which proves the body came from us and was not changed.
 */
public final class HmacSigner {

    private static final String ALGORITHM = "HmacSHA256";

    /**
     * Signs {@code timestamp + "." + body}. The timestamp is part of the signed text so a captured
     * request cannot be replayed later with a fresh timestamp.
     *
     * @param timestamp Unix time in seconds, the same value that is sent in the {@code t=} part of the header
     * @param body      the exact bytes-as-text that are sent; do not parse or reformat it before signing
     * @return the signature as lowercase hex
     */
    public String sign(String secret, long timestamp, String body) {
        return hmacSha256Hex(secret, timestamp + "." + body);
    }

    /** Builds the header value {@code t=<timestamp>,v1=<signature>}. */
    public String header(String secret, long timestamp, String body) {
        return "t=" + timestamp + ",v1=" + sign(secret, timestamp, body);
    }

    /** Plain HMAC-SHA256 of {@code data}, as lowercase hex. */
    String hmacSha256Hex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);   // Mac keeps internal state and is not thread-safe: create one per call
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not compute HMAC", e);
        }
    }
}
