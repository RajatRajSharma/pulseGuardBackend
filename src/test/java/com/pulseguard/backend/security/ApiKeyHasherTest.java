package com.pulseguard.backend.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyHasherTest {

    private static final String KEY = "pg_live_ab12cd34_0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    void sameKeyGivesSameHash() {
        assertThat(ApiKeyHasher.hash(KEY)).isEqualTo(ApiKeyHasher.hash(KEY));
    }

    @Test
    void hashIs32BytesAndDoesNotContainTheKey() {
        byte[] hash = ApiKeyHasher.hash(KEY);

        assertThat(hash).hasSize(32);
        assertThat(new String(hash, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("pg_live");
    }

    @Test
    void differentKeysGiveDifferentHashes() {
        assertThat(ApiKeyHasher.hash(KEY)).isNotEqualTo(ApiKeyHasher.hash(KEY + "x"));
    }

    @Test
    void matchesAcceptsTheCorrectKey() {
        assertThat(ApiKeyHasher.matches(KEY, ApiKeyHasher.hash(KEY))).isTrue();
    }

    @Test
    void matchesRejectsAKeyChangedByOneCharacter() {
        byte[] stored = ApiKeyHasher.hash(KEY);
        String changed = KEY.substring(0, KEY.length() - 1) + "0";

        assertThat(ApiKeyHasher.matches(changed, stored)).isFalse();
    }

    @Test
    void matchesRejectsAHashOfTheWrongLength() {
        assertThat(ApiKeyHasher.matches(KEY, new byte[]{1, 2, 3})).isFalse();
    }
}
