package dev.settle.core.reconciliation;

import dev.settle.core.settlement.SettlementCycle;
import dev.settle.messages.BankStatement;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Turns a bank's statement into amounts Settle can compare, or refuses it. A statement for the
 * wrong period, or one whose lines do not add up to its own totals, says nothing reliable about
 * what the bank booked, so it is asked for again rather than reconciled.
 */
final class StatementReader {

    static final class InvalidStatementException extends RuntimeException {
        InvalidStatementException(String message) {
            super(message);
        }
    }

    /** The statement's entries with their amounts in minor units, in the bank's order. */
    record Lines(List<Entry> entries, long total) {}

    record Entry(BankStatement.Entry source, long minorUnits) {}

    private static final Set<String> DIRECTIONS = Set.of(BankStatement.Entry.CREDIT, BankStatement.Entry.DEBIT);

    private StatementReader() {}

    static Lines read(BankStatement statement, SettlementCycle cycle, String bankCode) {
        require(bankCode.equals(statement.servicer()), "it is from " + statement.servicer());
        require(cycle.currency().getCurrencyCode().equals(statement.currency()), "it is in " + statement.currency());
        require(cycle.opensAt().equals(statement.fromDateTime()) && cycle.closesAt().equals(statement.toDateTime()),
                "it covers " + statement.fromDateTime() + " to " + statement.toDateTime());
        require(statement.numberOfEntries() == statement.entries().size(),
                "it announces " + statement.numberOfEntries() + " entries and has " + statement.entries().size());
        int digits = cycle.currency().getDefaultFractionDigits();
        List<Entry> entries = new ArrayList<>();
        long total = 0;
        for (BankStatement.Entry entry : statement.entries()) {
            require(!entry.bookingDateTime().isBefore(cycle.opensAt()) && entry.bookingDateTime().isBefore(cycle.closesAt()),
                    "entry " + entry.entryReference() + " was booked outside the period");
            require(DIRECTIONS.contains(entry.creditDebitIndicator()),
                    "entry " + entry.entryReference() + " is neither a credit nor a debit");
            long amount = minorUnits(entry.amount(), digits);
            require(amount > 0, "entry " + entry.entryReference() + " has no positive amount");
            try {
                total = Math.addExact(total, amount);
            } catch (ArithmeticException e) {
                throw new InvalidStatementException("its entries add up to more than an amount can be");
            }
            entries.add(new Entry(entry, amount));
        }
        require(total == minorUnits(statement.sum(), digits), "its entries do not add up to " + statement.sum());
        return new Lines(entries, total);
    }

    private static long minorUnits(String amount, int digits) {
        try {
            return new BigDecimal(amount).movePointRight(digits).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new InvalidStatementException("'" + amount + "' is not an amount");
        }
    }

    private static void require(boolean condition, String problem) {
        if (!condition) {
            throw new InvalidStatementException(problem);
        }
    }
}
