package dev.settle.core.console;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.List;

/**
 * A journal entry as a person reads it: which accounts it moved money between.
 *
 * @param type what the entry records, for example PAYMENT_ACCEPTED or SETTLEMENT
 * @param lines in the order they were posted; debits and credits add up to the same amount
 */
public record LedgerEntry(long id, String type, String currency, Instant createdAt, List<Line> lines) {

    /** One posting. Exactly one of {@code debit} and {@code credit} is set. {@code customer} is whether it is a customer's account and not Settle's own. */
    public record Line(String account, String debit, String credit, @JsonIgnore boolean customer) {}
}
