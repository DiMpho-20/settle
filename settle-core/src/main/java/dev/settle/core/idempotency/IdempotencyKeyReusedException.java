package dev.settle.core.idempotency;

/** The key was already used for a request with a different fingerprint (422). */
public class IdempotencyKeyReusedException extends RuntimeException {

    public IdempotencyKeyReusedException(String key) {
        super("Idempotency-Key " + key + " was already used with a different request");
    }
}
