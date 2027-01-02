package dev.settle.core.console;

import dev.settle.core.observability.Backlog;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Settle at one moment, in numbers. Nothing in it says who a customer is.
 *
 * @param now Settle's clock, so that a viewer with a wrong clock still sees correct times
 * @param payments payments made in the last 24 hours, by the state they are in now
 * @param incoming payments other banks sent in the last 24 hours, by state
 * @param returned how many of Settle's payments in the last 24 hours send such a payment back
 * @param inTransit money taken from payers whose payments have no outcome yet
 * @param waiting work that is waiting, and what of it needs a person
 * @param cycles the settlement cycles that take payments now, one for each currency in use
 * @param settled the cycle that was settled last; null if none was
 */
public record Overview(Instant now, Map<String, Long> payments, Map<String, Long> incoming, long returned, List<Desk.Amount> inTransit,
                       Backlog waiting, List<Cycle> cycles, Settled settled) {

    /** @param payments cleared and received payments that will be settled with it, so far */
    public record Cycle(long id, String currency, Instant closesAt, long payments) {}

    public record Settled(long id, String currency, Instant at) {}
}
