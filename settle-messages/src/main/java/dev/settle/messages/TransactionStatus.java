package dev.settle.messages;

/** Transaction status codes from the ISO 20022 external code set (subset). */
public enum TransactionStatus {
    /** AcceptedSettlementCompleted: the beneficiary's account has been credited. */
    ACSC,
    /** Rejected: the payment will not be completed; see the status reason. */
    RJCT
}
