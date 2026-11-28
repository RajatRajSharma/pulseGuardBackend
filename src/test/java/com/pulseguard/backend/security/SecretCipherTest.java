package com.pulseguard.backend.security;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretCipherTest {

    private static final String KEY_A = Base64.getEncoder().encodeToString(new byte[32]);          // 32 zero bytes
    private static final String KEY_B = Base64.getEncoder().encodeToString(filled((byte) 7));

    private final SecretCipher cipher = new SecretCipher(KEY_A);

    private static byte[] filled(byte value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, value);
        return bytes;
    }

    @Test
    void encryptThenDecryptGivesOriginal() {
        byte[] stored = cipher.encrypt("whsec_abc123");

        assertThat(cipher.decrypt(stored)).isEqualTo("whsec_abc123");
    }

    @Test
    void storedBytesDoNotContainThePlainText() {
        byte[] stored = cipher.encrypt("whsec_abc123");

        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("whsec_abc123");
    }

    @Test
    void sameInputGivesDifferentOutputBecauseIvIsRandom() {
        byte[] first = cipher.encrypt("whsec_abc123");
        byte[] second = cipher.encrypt("whsec_abc123");

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void changedDataIsRejected() {
        byte[] stored = cipher.encrypt("whsec_abc123");
        stored[stored.length - 1] ^= 1;                       // flip one bit

        assertThatThrownBy(() -> cipher.decrypt(stored)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void wrongKeyIsRejected() {
        byte[] stored = cipher.encrypt("whsec_abc123");

        assertThatThrownBy(() -> new SecretCipher(KEY_B).decrypt(stored)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void tooShortInputIsRejected() {
        assertThatThrownBy(() -> cipher.decrypt(new byte[]{1, 2, 3})).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keyMustBe32Bytes() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);

        assertThatThrownBy(() -> new SecretCipher(shortKey)).isInstanceOf(IllegalArgumentException.class);
    }
}
