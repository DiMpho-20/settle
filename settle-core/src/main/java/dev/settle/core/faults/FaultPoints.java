package dev.settle.core.faults;

import org.springframework.stereotype.Component;

/**
 * Named places between two steps where a test can stop the application as if it had crashed.
 * This implementation does nothing; tests replace it.
 */
@Component
public class FaultPoints {

    public enum Point {
        /** The payment is accepted but the transaction has not committed. */
        BEFORE_ACCEPT_COMMIT,
        /** The payment is accepted and committed; nothing has been sent. */
        AFTER_ACCEPT_COMMIT,
        /** The relay holds the claim and is about to send. */
        BEFORE_SEND,
        /** The bank has answered; nothing about the answer is recorded. */
        AFTER_SEND,
        /** The attempt is recorded; the payment and the outbox event are not updated. */
        AFTER_ATTEMPT_RECORDED,
        /** A status report's entries are posted; its transaction has not committed. */
        BEFORE_REPORT_COMMIT,
        /** A customer is credited for an incoming payment; the transaction has not committed. */
        BEFORE_INCOMING_COMMIT,
        /** The central bank has answered; Settle has recorded nothing of it. */
        AFTER_CENTRAL_BANK_ANSWER,
        /** A cycle's settlement entry is posted; its transaction has not committed. */
        BEFORE_SETTLEMENT_COMMIT,
        /** A bank statement is matched; its transaction has not committed. */
        BEFORE_RECONCILIATION_COMMIT
    }

    public void reach(Point point) {}
}
