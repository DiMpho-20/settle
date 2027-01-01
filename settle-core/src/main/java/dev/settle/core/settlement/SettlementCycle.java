package dev.settle.core.settlement;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Currency;

/**
 * The period from one cut-off (inclusive) to the next (exclusive) in one currency.
 *
 * @param closedAt when the central bank was first asked to settle it; null before, and if nothing cleared in it
 * @param journalEntryId the entry that settled it; null while open, or if nothing cleared in it
 */
public record SettlementCycle(long id, Currency currency, LocalDate businessDate, Instant opensAt, Instant closesAt,
                              Status status, Instant closedAt, Long journalEntryId, Instant settledAt) {

    public enum Status { OPEN, SETTLED }

    public boolean settled() {
        return status == Status.SETTLED;
    }

    /** Its amounts are with the central bank, so nothing joins it any more. */
    public boolean closed() {
        return closedAt != null;
    }

    boolean contains(Instant time) {
        return !time.isBefore(opensAt) && time.isBefore(closesAt);
    }
}
