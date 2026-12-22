package dev.settle.core.console;

import java.time.Instant;

/**
 * One recorded fact about a payment. What {@code what} holds depends on the kind: the new state,
 * how a delivery or enquiry ended, the status a bank reported, or the operator's action.
 *
 * @param at when it happened; for a delivery or enquiry, when it was sent
 * @param durationMs how long Settle waited for an answer; null unless something was sent
 * @param outcome what Settle did with a report (APPLIED, IGNORED, CONFLICT); null otherwise
 * @param operator who acted; null unless a person did
 */
public record PaymentEvent(Instant at, Kind kind, String what, Long durationMs, String outcome, String detail,
                           String operator) {

    /** In the order they are listed when they carry the same time, which is cause before effect. */
    public enum Kind { DELIVERY, ENQUIRY, REPORT, STATE, OPERATOR }
}
