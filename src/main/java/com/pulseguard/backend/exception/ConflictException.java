package com.pulseguard.backend.exception;

/** The request clashes with the current state of things. Answered with 409. */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
