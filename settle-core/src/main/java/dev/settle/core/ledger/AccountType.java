package dev.settle.core.ledger;

/** Account classification, which determines the account's normal side. */
public enum AccountType {
    ASSET(NormalSide.DEBIT),
    EXPENSE(NormalSide.DEBIT),
    LIABILITY(NormalSide.CREDIT),
    EQUITY(NormalSide.CREDIT),
    INCOME(NormalSide.CREDIT);

    private final NormalSide normalSide;

    AccountType(NormalSide normalSide) {
        this.normalSide = normalSide;
    }

    public NormalSide normalSide() {
        return normalSide;
    }

    public enum NormalSide {
        DEBIT,
        CREDIT
    }
}
