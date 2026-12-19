package dev.settle.core.ledger;

/** An account whose cached balance differs from the sum of its postings (an L4 violation). */
public record BalanceMismatch(AccountId accountId, long cachedBalance, long derivedBalance) {}
