package dev.settle.core.idempotency;

/** Another request with the same key did not finish within the wait limit (409). */
public class IdempotencyInProgressException extends RuntimeException {

    public IdempotencyInProgressException(String key, Throwable cause) {
        super("A request with Idempotency-Key " + key + " is still being processed", cause);
    }
}
