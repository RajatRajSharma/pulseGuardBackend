package com.pulseguard.backend.entity;

import java.util.List;

public enum EndpointState {
    /** Normal. */
    ACTIVE,
    /** The circuit breaker is open. Events are still accepted and wait for the endpoint to recover. */
    PAUSED_BY_BREAKER,
    /** Switched off by a person. New events are not queued for it, and queued ones are not sent. */
    DISABLED;

    /** The states in which a new event is queued for the endpoint. */
    public static final List<EndpointState> ACCEPTING_EVENTS = List.of(ACTIVE, PAUSED_BY_BREAKER);
}
