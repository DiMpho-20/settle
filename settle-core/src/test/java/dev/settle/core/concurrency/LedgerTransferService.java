package dev.settle.core.concurrency;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import java.util.Currency;

/** Settle's real implementation behind the same interface as the naive one. */
final class LedgerTransferService implements TransferService {

    private final Ledger ledger;
    private final Currency currency;

    LedgerTransferService(Ledger ledger, Currency currency) {
        this.ledger = ledger;
        this.currency = currency;
    }

    @Override
    public void transfer(AccountId from, AccountId to, long minorUnits) {
        // Payer and payee are customer (liability) accounts: debit the payer, credit the payee.
        ledger.post(JournalEntryRequest.builder("TRANSFER", currency)
                .debit(from, minorUnits)
                .credit(to, minorUnits)
                .build());
    }
}
