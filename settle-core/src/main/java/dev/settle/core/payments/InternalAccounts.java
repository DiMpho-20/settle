package dev.settle.core.payments;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import java.util.Currency;
import org.springframework.stereotype.Component;

/**
 * The home institution's internal accounts used by off-us payments and settlement, created on first use and
 * found by their well-known codes afterwards. See docs/design/off-us-payments.md.
 */
@Component
public class InternalAccounts {

    private final Ledger ledger;

    public InternalAccounts(Ledger ledger) {
        this.ledger = ledger;
    }

    /** Funds taken from payers whose off-us payments have not yet cleared or been reversed. */
    public AccountId inTransit(Currency currency) {
        return ensure("IN-TRANSIT-" + currency.getCurrencyCode(), "Payments in transit " + currency, currency);
    }

    /** What the home institution owes participant {@code code} for cleared payments, until settlement. */
    public AccountId dueTo(String participantCode, Currency currency) {
        return ensure("DUE-TO-" + participantCode + "-" + currency.getCurrencyCode(),
                "Due to " + participantCode + " " + currency, currency);
    }

    /** The home institution's funds at the simulated central bank, which net positions are paid from. */
    public AccountId settlement(Currency currency) {
        return ensure("SETTLEMENT-" + currency.getCurrencyCode(), "Settlement account at the central bank " + currency,
                AccountType.ASSET, currency);
    }

    private AccountId ensure(String code, String name, Currency currency) {
        return ensure(code, name, AccountType.LIABILITY, currency);
    }

    private AccountId ensure(String code, String name, AccountType type, Currency currency) {
        return ledger.accountByCode(code).map(Account::id).orElseGet(() -> {
            try {
                return ledger.openAccount(code, name, type, currency).id();
            } catch (LedgerException e) {
                // Lost a creation race with another transaction: the account exists now.
                return ledger.accountByCode(code).map(Account::id).orElseThrow(() -> e);
            }
        });
    }
}
