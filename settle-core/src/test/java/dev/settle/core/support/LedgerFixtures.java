package dev.settle.core.support;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.Money;
import java.util.Currency;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Creates funded customer accounts through the real ledger API. */
@Component
public class LedgerFixtures {

    private final Ledger ledger;

    public LedgerFixtures(Ledger ledger) {
        this.ledger = ledger;
    }

    /** A customer (liability) account with no overdraft, funded with {@code openingBalance} minor units. */
    public Account customer(Currency currency, long openingBalance) {
        Account account = ledger.openAccount("CUST-" + UUID.randomUUID(), "test customer",
                AccountType.LIABILITY, currency, Money.of(0, currency));
        if (openingBalance > 0) {
            Account funding = ledger.openAccount("FUND-" + UUID.randomUUID(), "test funding", AccountType.EQUITY, currency);
            ledger.post(JournalEntryRequest.builder("DEPOSIT", currency)
                    .debit(funding.id(), openingBalance)
                    .credit(account.id(), openingBalance)
                    .build());
        }
        return account;
    }

    public long holderBalance(Account account) {
        return ledger.balance(account.id()).holderAmount().minorUnits();
    }
}
