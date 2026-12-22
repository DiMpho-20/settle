package dev.settle.core.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * A message to send.
 *
 * @param attempts how often it has been claimed, including the claim that returned this
 * @param attemptLimit the claim after which a failure is final
 * @param finishedAt when it was delivered or given up; null while pending
 */
public record OutboxEvent(long id, UUID paymentId, Status status, int attempts, int attemptLimit,
                          String lastError, Instant createdAt, Instant finishedAt) {

    public enum Status { PENDING, DELIVERED, DEAD }

    public boolean isLastAttempt() {
        return attempts >= attemptLimit;
    }
}
