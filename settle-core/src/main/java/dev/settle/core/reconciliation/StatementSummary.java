package dev.settle.core.reconciliation;

import java.time.Instant;

/** One bank's reconciled statement for a cycle, in numbers. The total is in minor units. */
public record StatementSummary(String bankCode, Instant receivedAt, int lines, long totalMinorUnits, int matched,
                               int exceptions, int openExceptions) {}
