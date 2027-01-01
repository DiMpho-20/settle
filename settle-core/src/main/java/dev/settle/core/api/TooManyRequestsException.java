package dev.settle.core.api;

import java.time.Duration;

/** The caller did something more often than is allowed. */
class TooManyRequestsException extends RuntimeException {

    private final String type;
    private final Duration retryAfter;

    TooManyRequestsException(String type, String message, Duration retryAfter) {
        super(message);
        this.type = type;
        this.retryAfter = retryAfter;
    }

    String type() {
        return type;
    }

    Duration retryAfter() {
        return retryAfter;
    }
}
