package dev.settle.core.simulation;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.PaymentService;
import java.util.Currency;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Opens customers' accounts and funds them from a synthetic account, so that no real money is needed. */
@Service
public class SyntheticMoney {

    private final Ledger ledger;

    SyntheticMoney(Ledger ledger) {
        this.ledger = ledger;
    }

    /** @param name null for the account's code */
    public Account openCustomer(String name, Currency currency, Money floor) {
        String code = PaymentService.CUSTOMER_ACCOUNT_PREFIX + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        return ledger.openAccount(code, name == null ? code : name, AccountType.LIABILITY, currency, floor);
    }

    /**
     * Credits a customer's account. Settle's own accounts are refused: money in transit, settlement
     * accounts and the like stand for payments, and a deposit would leave them with money that belongs
     * to no payment.
     */
    public void deposit(Account account, Money amount) {
        PaymentService.requireCustomerAccount(account);
        Account funding = ledger.ensureAccount("SIM-FUNDING-" + account.currency().getCurrencyCode(),
                "Simulation funding " + account.currency(), AccountType.EQUITY, account.currency());
        ledger.post(JournalEntryRequest.builder("SIMULATED_DEPOSIT", account.currency())
                .description("Synthetic funding for simulation")
                .debit(funding.id(), amount.minorUnits())
                .credit(account.id(), amount.minorUnits())
                .build());
    }
}
