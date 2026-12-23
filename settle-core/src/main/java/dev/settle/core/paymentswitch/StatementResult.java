package dev.settle.core.paymentswitch;

import dev.settle.messages.BankStatement;

/**
 * The answer to a request for a statement.
 *
 * @param statement null if there is none to work with
 * @param payload the answer exactly as it arrived, kept for audit
 * @param problem why there is no statement; null if there is one
 */
public record StatementResult(BankStatement statement, String payload, String problem) {

    static StatementResult none(String problem) {
        return new StatementResult(null, null, problem);
    }
}
