package dev.settle.core.ledger;

import java.util.Objects;

/**
 * One line of a journal entry: a signed amount in minor units against one account.
 * Use {@link #debit} and {@link #credit} rather than choosing signs by hand.
 */
public record PostingLine(AccountId accountId, long amount) {

    public PostingLine {
        Objects.requireNonNull(accountId, "accountId");
        if (amount == 0) {
            throw new IllegalArgumentException("Posting amount must not be zero");
        }
    }

    public static PostingLine debit(AccountId accountId, long minorUnits) {
        return new PostingLine(accountId, requirePositive(minorUnits));
    }

    public static PostingLine credit(AccountId accountId, long minorUnits) {
        return new PostingLine(accountId, Math.negateExact(requirePositive(minorUnits)));
    }

    private static long requirePositive(long minorUnits) {
        if (minorUnits <= 0) {
            throw new IllegalArgumentException("Amount must be positive, was " + minorUnits);
        }
        return minorUnits;
    }
}
