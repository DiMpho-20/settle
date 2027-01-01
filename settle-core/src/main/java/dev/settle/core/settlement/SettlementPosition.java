package dev.settle.core.settlement;

/**
 * What one bank receives (positive) or pays (negative) when a cycle settles.
 *
 * @param payments how many payments from Settle's customers it nets
 * @param incoming how many payments to Settle's customers it nets
 * @param incomingMinorUnits what those add up to
 */
public record SettlementPosition(String bankCode, int payments, int incoming, long incomingMinorUnits, long netMinorUnits) {}
