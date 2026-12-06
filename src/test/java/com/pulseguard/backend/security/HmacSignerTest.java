package com.pulseguard.backend.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HmacSignerTest {

    private final HmacSigner signer = new HmacSigner();

    @Test
    void matchesRfc4231TestCase1() {
        // RFC 4231 §4.2: key = 20 bytes of 0x0b, data = "Hi There"
        String key = "\u000b".repeat(20);

        assertThat(signer.hmacSha256Hex(key, "Hi There"))
                .isEqualTo("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7");
    }

    @Test
    void matchesRfc4231TestCase2() {
        // RFC 4231 §4.3: key = "Jefe"
        assertThat(signer.hmacSha256Hex("Jefe", "what do ya want for nothing?"))
                .isEqualTo("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
    }

    @Test
    void signsTimestampDotBody() {
        // Value computed independently with Python: hmac.new(secret, b'1731500000.{"amount":10}', sha256)
        assertThat(signer.sign("whsec_test_secret", 1731500000L, "{\"amount\":10}"))
                .isEqualTo("7d5468b5b5f9f73c47dd34180fe63295358200f9316deec983095f03429afeea");
    }

    @Test
    void headerHasTimestampAndSignature() {
        assertThat(signer.header("whsec_test_secret", 1731500000L, "{\"amount\":10}"))
                .isEqualTo("t=1731500000,v1=7d5468b5b5f9f73c47dd34180fe63295358200f9316deec983095f03429afeea");
    }

    @Test
    void changingBodyOrTimestampChangesSignature() {
        String original = signer.sign("s", 100L, "{\"a\":1}");

        assertThat(signer.sign("s", 100L, "{\"a\":2}")).isNotEqualTo(original);
        assertThat(signer.sign("s", 101L, "{\"a\":1}")).isNotEqualTo(original);
        assertThat(signer.sign("other", 100L, "{\"a\":1}")).isNotEqualTo(original);
    }
}
