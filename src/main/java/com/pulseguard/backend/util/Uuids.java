package com.pulseguard.backend.util;

import java.security.SecureRandom;
import java.util.UUID;

/** UUID version 7: the first 48 bits are the time, so ids sort by creation time and database indexes stay compact. */
public final class Uuids {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Uuids() {}

    public static UUID v7() {
        long millis = System.currentTimeMillis();

        // High 64 bits: 48 bits time | 4 bits version (7) | 12 random bits
        long high = (millis << 16) | 0x7000L | (RANDOM.nextInt() & 0x0FFFL);

        // Low 64 bits: 2 bits variant (10) | 62 random bits
        long low = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;

        return new UUID(high, low);
    }
}
