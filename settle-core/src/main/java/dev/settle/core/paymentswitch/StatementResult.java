package dev.settle.core.paymentswitch;

import dev.settle.messages.BankStatement;

/**
 * The answer to a request for a statement.
 *
 * @param problem why there is no statement; {@code NONE} if there is one
 * @param detail the problem in words; null if there is none
 * @param statement null if there is none to work with
 * @param payload the answer exactly as it arrived, kept for audit; null if there was no complete one
 */
public record StatementResult(Problem problem, String detail, BankStatement statement, String payload) {

    public enum Problem {
        NONE,
        /** No statement was sent, which can change by itself: no answer, an error, or the period is not over at the bank. */
        NOT_SENT,
        /** The answer is not a statement. */
        UNREADABLE,
        /** The answer was larger than Settle reads. */
        TOO_LARGE,
        /** The bank says that it no longer has its books for the period. */
        LOST
    }

    static StatementResult none(Problem problem, String detail, String payload) {
        return new StatementResult(problem, detail, null, payload);
    }
}
