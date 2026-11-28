package com.pulseguard.backend.dto.response;

import java.util.List;

public record PageResponse<T>(
        List<T> items,
        String nextCursor   // null on the last page
) {}
