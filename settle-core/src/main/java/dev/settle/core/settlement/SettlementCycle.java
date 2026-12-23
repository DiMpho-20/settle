package dev.settle.core.settlement;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Currency;

/**
 * The period from one cut-off (inclusive) to the next (exclusive) in one currency.
 *
 * @param journalEntryId the entry that settled it; null while open, or if nothing cleared in it
 */
public record SettlementCycle(long id, Currency currency, LocalDate businessDate, Instant opensAt, Instant closesAt,
                              Status status, Long journalEntryId, Instant settledAt) {

    public enum Status { OPEN, SETTLED }

    public boolean settled() {
        return status == Status.SETTLED;
    }

    boolean contains(Instant time) {
        return !time.isBefore(opensAt) && time.isBefore(closesAt);
    }
}
