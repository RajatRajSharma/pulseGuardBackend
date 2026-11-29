package com.pulseguard.backend.util;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class UuidsTest {

    @Test
    void hasVersion7AndTheStandardVariant() {
        UUID id = Uuids.v7();

        assertThat(id.version()).isEqualTo(7);
        assertThat(id.variant()).isEqualTo(2);
    }

    @Test
    void firstBitsAreTheCurrentTimeInMilliseconds() {
        long before = System.currentTimeMillis();
        UUID id = Uuids.v7();
        long after = System.currentTimeMillis();

        long embeddedMillis = id.getMostSignificantBits() >>> 16;

        assertThat(embeddedMillis).isBetween(before, after);
    }

    @Test
    void idsCreatedLaterSortAfterEarlierOnes() throws Exception {
        UUID earlier = Uuids.v7();
        Thread.sleep(3);
        UUID later = Uuids.v7();

        assertThat(earlier.compareTo(later)).isNegative();
    }

    @Test
    void thousandsOfIdsAreAllDifferent() {
        Set<UUID> ids = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            ids.add(Uuids.v7());
        }

        assertThat(ids).hasSize(10_000);
    }
}
