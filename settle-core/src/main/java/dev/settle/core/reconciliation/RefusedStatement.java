package dev.settle.core.reconciliation;

import java.time.Instant;
import java.time.LocalDate;

/**
 * A bank's statement for a settled cycle that Settle could not use.
 *
 * @param reason why the latest one was refused
 * @param answerStart the beginning of the latest answer; null if it was too large to read
 * @param answerLength its length in characters; null in the same case
 * @param times how often the bank sent something that was refused
 * @param laterWaiting later cycles of the same currency that this bank has given no statement for either; 0 once this one is resolved
 * @param resolvedAt when a usable statement arrived; null while there is none
 */
public record RefusedStatement(String bankCode, long cycleId, String currency, LocalDate businessDate, Kind kind,
                               String reason, String answerStart, Integer answerLength, Instant firstRefusedAt,
                               Instant lastRefusedAt, int times, int laterWaiting, Instant resolvedAt) {

    public enum Kind {
        /** The answer is not a statement at all. */
        UNREADABLE,
        /** Larger than {@code settle.switch.max-statement-size}. */
        TOO_LARGE,
        /** A statement, but not the one asked for, or one that contradicts itself. */
        INVALID,
        /** No statement: the bank lost its books for the cycle. It is not asked again, and nobody can do anything about it. */
        LOST
    }
}
