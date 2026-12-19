package dev.settle.core.api;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Balance;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Read-only account view: the balance as the account holder sees it. */
@RestController
class AccountController {

    record AccountResponse(long id, String code, String name, String type, String currency, String balance,
                           String floor, long version) {

        static AccountResponse from(Balance balance) {
            var account = balance.account();
            return new AccountResponse(account.id().value(), account.code(), account.name(), account.type().name(),
                    account.currency().getCurrencyCode(), balance.holderAmount().toMajorUnits().toPlainString(),
                    balance.holderFloor() == null ? null : balance.holderFloor().toMajorUnits().toPlainString(),
                    balance.version());
        }
    }

    private final Ledger ledger;

    AccountController(Ledger ledger) {
        this.ledger = ledger;
    }

    @GetMapping("/accounts/{id}")
    AccountResponse get(@PathVariable long id) {
        try {
            return AccountResponse.from(ledger.balance(new AccountId(id)));
        } catch (LedgerException e) {
            throw new NotFoundException("No account " + id);
        }
    }
}
