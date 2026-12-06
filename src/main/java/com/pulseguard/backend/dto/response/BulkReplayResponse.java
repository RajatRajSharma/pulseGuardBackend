package com.pulseguard.backend.dto.response;

import java.util.UUID;

/**
 * @param bulkId   groups the audit rows of this call
 * @param replayed how many deliveries were queued again
 * @param failed   how many could not be queued (the queue was unreachable); call again later
 * @param more     true when the limit was reached, so more failed deliveries may be waiting
 */
public record BulkReplayResponse(UUID bulkId, int replayed, int failed, boolean more) {}
