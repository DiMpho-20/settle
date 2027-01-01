package dev.settle.core.console;

import dev.settle.core.reconciliation.RefusedStatement;
import java.time.Instant;
import java.util.List;

/**
 * The operator desk at one moment.
 *
 * @param now Settle's clock, so that a viewer with a wrong clock still sees correct ages
 * @param inTransit money taken from payers whose payments have no outcome yet
 * @param refusedStatements statements of other banks that Settle could not use, with no good one since
 */
public record Desk(Instant now, List<Amount> inTransit, List<Item> open, List<RefusedStatement> refusedStatements,
                   List<PaymentSummary> finished) {

    public record Amount(String amount, String currency) {}

    /**
     * Something without an ending: a payment in flight, or a report that cannot be right.
     *
     * @param canResolve whether an operator may end the payment now
     * @param resolvableFrom when that becomes possible, because the instruction can no longer arrive
     * @param retryableEvent the dead letter that may safely be sent again, if there is one
     * @param neverSent whether Settle gave up before it wrote an instruction, so that a refund is safe at once
     * @param conflict the conflicting report nobody has reviewed yet, if this is one
     */
    public record Item(PaymentSummary payment, String explanation, Instant nextCheckAt, boolean canResolve,
                       Instant resolvableFrom, Long retryableEvent, boolean neverSent, Conflict conflict) {}

    /** @param kind what is wrong with the report: OUTCOME, REUSED_ID or TWO_PAYMENTS */
    public record Conflict(long reportId, String kind, String messageId, String bankCode, String reportedStatus, Instant receivedAt) {}
}
