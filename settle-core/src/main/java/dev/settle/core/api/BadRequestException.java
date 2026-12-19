package dev.settle.core.api;

/** The HTTP request itself is malformed (400). */
class BadRequestException extends RuntimeException {

    BadRequestException(String message) {
        super(message);
    }
}
