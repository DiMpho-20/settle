package dev.settle.core.ledger;

public record JournalEntryId(long value) {

    @Override
    public String toString() {
        return Long.toString(value);
    }
}
