package com.pulseguard.backend.util;

import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.exception.BadRequestException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/**
 * "Where did the last page end?" = the sort key of the last row: (createdAt, id).
 * Sent to the client as an opaque text token, e.g. "MjAyNi0xMS0yMlQwOTo1NzoyNS42MjMxMTVafDAxYTIw...".
 */
public record EndpointCursor(Instant createdAt, UUID id) {

    public static EndpointCursor of(Endpoint endpoint) {
        return new EndpointCursor(endpoint.getCreatedAt(), endpoint.getId());
    }

    public String encode() {
        String raw = createdAt + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static EndpointCursor decode(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = raw.split("\\|");
            return new EndpointCursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        } catch (RuntimeException e) {
            throw new BadRequestException("Invalid cursor");
        }
    }
}
