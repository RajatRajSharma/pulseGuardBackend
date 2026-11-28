package com.pulseguard.backend.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Encrypts/decrypts webhook signing secrets before they go into the database (AES-256-GCM).
 *
 * Stored layout (one byte[] in the secret_enc column):
 *   [ 1 byte key version ][ 12 bytes random IV ][ ciphertext + 16 byte auth tag ]
 */
@Component
public class SecretCipher {

    private static final byte KEY_VERSION = 1;          // lets us rotate the master key later
    private static final int IV_LENGTH = 12;            // the standard IV size for GCM
    private static final int TAG_LENGTH_BITS = 128;     // authentication tag: detects any tampering
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey key;

    public SecretCipher(@Value("${pulseguard.crypto.secret-key}") String base64Key) {
        byte[] keyBytes = Base64.getDecoder().decode(base64Key);
        if (keyBytes.length != 32) {
            throw new IllegalArgumentException("pulseguard.crypto.secret-key must be 32 bytes (base64 encoded)");
        }
        this.key = new SecretKeySpec(keyBytes, "AES");
    }

    public byte[] encrypt(String plainText) {
        try {
            byte[] iv = new byte[IV_LENGTH];
            RANDOM.nextBytes(iv);                         // NEW random IV for every encryption, never reuse

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");   // Cipher is not thread-safe: create per call
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] cipherText = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));

            return ByteBuffer.allocate(1 + IV_LENGTH + cipherText.length)
                    .put(KEY_VERSION)
                    .put(iv)
                    .put(cipherText)
                    .array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not encrypt secret", e);
        }
    }

    public String decrypt(byte[] stored) {
        if (stored == null || stored.length < 1 + IV_LENGTH + TAG_LENGTH_BITS / 8) {
            throw new IllegalArgumentException("Encrypted secret is too short or empty");
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(stored);
            byte version = buffer.get();
            if (version != KEY_VERSION) {
                throw new IllegalArgumentException("Unknown key version: " + version);
            }
            byte[] iv = new byte[IV_LENGTH];
            buffer.get(iv);
            byte[] cipherText = new byte[buffer.remaining()];
            buffer.get(cipherText);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            return new String(cipher.doFinal(cipherText), StandardCharsets.UTF_8);   // throws if tampered/wrong key
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not decrypt secret (wrong key or data was changed)", e);
        }
    }
}
