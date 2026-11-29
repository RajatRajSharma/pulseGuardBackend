package com.pulseguard.backend.exception;

/** A system we depend on (Kafka, Redis) failed. The client can retry. Answered with 503. */
public class ServiceUnavailableException extends RuntimeException {

    public ServiceUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
