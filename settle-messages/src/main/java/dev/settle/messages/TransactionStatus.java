package dev.settle.messages;

/** Transaction status codes from the ISO 20022 external code set (subset). */
public enum TransactionStatus {
    /** AcceptedSettlementCompleted: the beneficiary's account has been credited. */
    ACSC,
    /** Pending: the instruction was received and its outcome is not decided yet. Not final. */
    PDNG,
    /** Rejected: the payment will not be completed; see the status reason. */
    RJCT;

    /** Whether this status settles the payment's fate, as opposed to reporting progress. */
    public boolean isFinal() {
        return this != PDNG;
    }
}
