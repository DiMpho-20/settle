package dev.settle.core.reconciliation;

import java.time.Instant;
import java.util.UUID;

/**
 * A difference between Settle and a bank, as the exception queue shows it. Amounts are in minor
 * units.
 *
 * @param kind one of the {@code StatementMatcher.Result} names other than MATCHED
 * @param paymentId the payment Settle sent; null if the difference is not about one
 * @param incomingPaymentId the payment Settle received; both are null if the bank booked something Settle does not know
 * @param entryReference the bank's reference for the line; null if the payment is missing
 * @param resolution null while the exception is open
 */
public record ReconciliationException(
        long id, String kind, String reason, String bankCode, long cycleId, String currency, UUID paymentId,
        UUID incomingPaymentId, String paymentState, Long paymentMinorUnits, String entryReference, Long bookedMinorUnits, Instant bookedAt,
        Instant raisedAt, Resolution resolution) {

    /** {@code operator} is null if a later statement or cycle explained the difference. */
    public record Resolution(String operator, String reason, Instant resolvedAt) {}
}
