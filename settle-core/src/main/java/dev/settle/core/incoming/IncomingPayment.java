package dev.settle.core.incoming;

import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * An instruction from another bank and what was decided about it.
 *
 * @param messageId the bank's id for the message; the same message always gets the same answer
 * @param endToEndId the bank's reference for the payment; credited at most once
 * @param reasonCode null unless it was rejected
 * @param reportId message id of the answer
 */
public record IncomingPayment(UUID id, String participantCode, String messageId, String endToEndId, State state,
                              String creditorAccount, long minorUnits, String currency, String debtorName,
                              String debtorAccount, String reference, Instant expiresAt, String reasonCode, String reason,
                              String reportId, Instant decidedAt, Long journalEntryId, Long settlementCycleId) {

    public enum State {
        /** The customer has the money. The bank pays Settle for it when the cycle is settled. */
        CREDITED,
        /** Nobody was credited, and nobody will be under this message id. */
        REJECTED,
        SETTLED
    }

    /** The answer to the bank, which is the same whenever it is given. */
    public PaymentStatusReport report() {
        return new PaymentStatusReport(reportId, decidedAt, messageId, endToEndId,
                state == State.REJECTED ? TransactionStatus.RJCT : TransactionStatus.ACSC, reasonCode, reason);
    }
}
