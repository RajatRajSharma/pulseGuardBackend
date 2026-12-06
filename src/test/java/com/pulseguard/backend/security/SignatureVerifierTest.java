package com.pulseguard.backend.security;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class SignatureVerifierTest {

    private static final String SECRET = "whsec_test_secret";
    private static final String BODY = "{\"amount\":10}";
    private static final Duration TOLERANCE = Duration.ofMinutes(5);
    private static final Instant NOW = Instant.ofEpochSecond(1731500000L);

    private final SignatureVerifier verifier = new SignatureVerifier();
    private final HmacSigner signer = new HmacSigner();

    private String headerAt(long timestamp) {
        return signer.header(SECRET, timestamp, BODY);
    }

    @Test
    void acceptsValidSignatureWithinTolerance() {
        assertThat(verifier.verify(headerAt(NOW.getEpochSecond()), BODY, SECRET, NOW, TOLERANCE)).isTrue();
        assertThat(verifier.verify(headerAt(NOW.getEpochSecond() - 299), BODY, SECRET, NOW, TOLERANCE)).isTrue();
    }

    @Test
    void rejectsOldTimestamp() {
        assertThat(verifier.verify(headerAt(NOW.getEpochSecond() - 301), BODY, SECRET, NOW, TOLERANCE)).isFalse();
    }

    @Test
    void rejectsTimestampFarInTheFuture() {
        assertThat(verifier.verify(headerAt(NOW.getEpochSecond() + 301), BODY, SECRET, NOW, TOLERANCE)).isFalse();
    }

    @Test
    void rejectsChangedBodyOrWrongSecret() {
        String header = headerAt(NOW.getEpochSecond());

        assertThat(verifier.verify(header, "{\"amount\":11}", SECRET, NOW, TOLERANCE)).isFalse();
        assertThat(verifier.verify(header, BODY, "wrong_secret", NOW, TOLERANCE)).isFalse();
    }

    @Test
    void rejectsMissingOrMalformedHeader() {
        assertThat(verifier.verify(null, BODY, SECRET, NOW, TOLERANCE)).isFalse();
        assertThat(verifier.verify("", BODY, SECRET, NOW, TOLERANCE)).isFalse();
        assertThat(verifier.verify("t=abc,v1=ff", BODY, SECRET, NOW, TOLERANCE)).isFalse();
        assertThat(verifier.verify("t=1731500000", BODY, SECRET, NOW, TOLERANCE)).isFalse();
        assertThat(verifier.verify("v1=ff", BODY, SECRET, NOW, TOLERANCE)).isFalse();
    }
}
