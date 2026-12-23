package dev.settle.core.settlement;

/**
 * What one bank receives (positive) or pays (negative) when a cycle settles.
 *
 * @param payments how many payments it nets
 */
public record SettlementPosition(String bankCode, int payments, long netMinorUnits) {}
