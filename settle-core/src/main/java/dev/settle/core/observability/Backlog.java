package dev.settle.core.observability;

import java.util.Map;

/**
 * Work that is waiting, in numbers.
 *
 * @param inFlight payments that wait on another bank, by state
 * @param deadLetters instructions given up on, for payments still in flight
 * @param unreviewedConflicts contradictory reports nobody has reviewed
 * @param openExceptions differences with a bank's statement nobody has explained
 * @param refusedStatements statements that could not be used, with no good one since
 * @param unconfirmedCycles closed cycles that the central bank has not confirmed
 */
public record Backlog(Map<String, Long> inFlight, double oldestInFlightSeconds, long outboxPending, double outboxLagSeconds,
                      long deadLetters, long unreviewedConflicts, long openExceptions, long refusedStatements, long unconfirmedCycles) {}
