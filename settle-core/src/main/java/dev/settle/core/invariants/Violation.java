package dev.settle.core.invariants;

/** One row that breaks an invariant, e.g. a single unbalanced journal entry. */
public record Violation(String invariantId, String description, String detail) {

    @Override
    public String toString() {
        return invariantId + " " + description + ": " + detail;
    }
}
