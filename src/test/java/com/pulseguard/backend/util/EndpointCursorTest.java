package com.pulseguard.backend.util;

import com.pulseguard.backend.exception.BadRequestException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EndpointCursorTest {

    @Test
    void encodeThenDecodeGivesSameValues() {
        EndpointCursor original = new EndpointCursor(Instant.parse("2026-11-22T09:57:25.623115Z"), UUID.randomUUID());

        EndpointCursor decoded = EndpointCursor.decode(original.encode());

        assertThat(decoded).isEqualTo(original);
    }

    @Test
    void garbageIsRejectedAsBadRequest() {
        assertThatThrownBy(() -> EndpointCursor.decode("not-a-cursor!!"))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void validBase64WithWrongContentIsRejected() {
        String wrongContent = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("hello".getBytes());

        assertThatThrownBy(() -> EndpointCursor.decode(wrongContent))
                .isInstanceOf(BadRequestException.class);
    }
}
