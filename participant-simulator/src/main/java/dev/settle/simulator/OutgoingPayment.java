package dev.settle.simulator;

import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.time.Instant;

/**
 * A payment that a customer of this bank makes to a customer of Settle.
 *
 * @param outcome null until Settle's answer is known
 */
public record OutgoingPayment(CreditTransferInstruction instruction, Outcome outcome) {

    public enum State {
        /** Settle has not answered yet. The customer's money is not booked. */
        SENT,
        CREDITED,
        REJECTED,
        /** Settle never got it and, because it has expired, never will take it. */
        NOT_RECEIVED
    }

    /**
     * @param report what Settle answered; null if it never received the instruction
     * @param at when the bank learned it, which is also when it books the debit
     */
    record Outcome(String messageId, PaymentStatusReport report, Instant at) {}

    public State state() {
        if (outcome == null) {
            return State.SENT;
        }
        if (outcome.report() == null) {
            return State.NOT_RECEIVED;
        }
        return outcome.report().transactionStatus() == TransactionStatus.ACSC ? State.CREDITED : State.REJECTED;
    }
}
