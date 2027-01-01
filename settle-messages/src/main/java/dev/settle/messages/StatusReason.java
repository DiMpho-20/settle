package dev.settle.messages;

/** Status reason codes from the ISO 20022 external code set (subset used by Settle). */
public final class StatusReason {

    /** IncorrectAccountNumber: the creditor account does not exist at the receiving bank. */
    public static final String INCORRECT_ACCOUNT_NUMBER = "AC01";
    /** ClosedAccountNumber: the creditor account existed and is closed. */
    public static final String ACCOUNT_CLOSED = "AC04";
    /** NotAllowedAmount: the account cannot take this amount. */
    public static final String AMOUNT_NOT_ALLOWED = "AM02";
    /** NotAllowedCurrency: the account is in another currency. */
    public static final String CURRENCY_NOT_ALLOWED = "AM03";
    /** Duplication: the payment was already credited under another message id. */
    public static final String DUPLICATE = "AM05";
    /** InsufficientFunds. */
    public static final String INSUFFICIENT_FUNDS = "AM04";
    /** InvalidCutOffTime: the instruction arrived after its expiry, so it was not processed. */
    public static final String EXPIRED = "TM01";
    /** Narrative: see additional information. */
    public static final String NARRATIVE = "NARR";

    private StatusReason() {}
}
