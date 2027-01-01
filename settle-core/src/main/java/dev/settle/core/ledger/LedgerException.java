package dev.settle.core.ledger;

/** A ledger rule was violated. The reason says which, so callers can map it to a response. */
public class LedgerException extends RuntimeException {

    public enum Reason {
        ACCOUNT_NOT_FOUND,
        ACCOUNT_CLOSED,
        CURRENCY_MISMATCH,
        DUPLICATE_ACCOUNT_CODE,
        UNBALANCED_ENTRY,
        INSUFFICIENT_FUNDS,
        DUPLICATE_ENTRY,
        AMOUNT_OUT_OF_RANGE,
        INTEGRITY_VIOLATION
    }

    private final Reason reason;

    public LedgerException(Reason reason, String message) {
        this(reason, message, null);
    }

    public LedgerException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
