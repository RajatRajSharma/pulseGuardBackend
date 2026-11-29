package com.pulseguard.backend.service;

import com.pulseguard.backend.dto.response.EventAccepted;

/** What the controller needs after an ingest: the answer body, and the rate limit budget left for the header. */
public record IngestResult(EventAccepted event, long rateLimitRemaining) {}
