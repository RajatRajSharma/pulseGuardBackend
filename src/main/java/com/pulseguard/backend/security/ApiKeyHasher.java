package com.pulseguard.backend.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class ApiKeyHasher {
    private ApiKeyHasher() {}

    public static byte[] hash(String fullKey) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(fullKey.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e){
            throw new IllegalStateException("SHA-256 algorithm is not available", e);
        }
    }

    public static boolean matches(String fullKey, byte[] storedHash) {
        return MessageDigest.isEqual(hash(fullKey), storedHash); // constant-time compare, safe against timing attacks
    }
}
