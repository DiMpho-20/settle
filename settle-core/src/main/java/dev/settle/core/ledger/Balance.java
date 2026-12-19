package dev.settle.core.ledger;

/**
 * An account's balance. {@link #ledgerAmount()} is the raw signed sum of postings
 * (debit positive). {@link #holderAmount()} is the balance as the account's holder would read it:
 * positive when the account is on its normal side.
 */
public record Balance(Account account, Money ledgerAmount, long version, Money holderFloor) {

    /** The lowest holder-view balance allowed, or {@code null} when the account has no floor. */
    @Override
    public Money holderFloor() {
        return holderFloor;
    }


    public Money holderAmount() {
        return account.type().normalSide() == AccountType.NormalSide.DEBIT ? ledgerAmount : ledgerAmount.negate();
    }
}
