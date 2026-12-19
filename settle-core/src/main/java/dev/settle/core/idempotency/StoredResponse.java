package dev.settle.core.idempotency;

/** An HTTP response as stored against an idempotency key, replayed byte for byte. */
public record StoredResponse(int status, String body, String resourceId, boolean replayed) {

    public static StoredResponse of(int status, String body, String resourceId) {
        return new StoredResponse(status, body, resourceId, false);
    }
}
