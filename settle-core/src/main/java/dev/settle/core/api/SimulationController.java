package dev.settle.core.api;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.ledger.Money;
import java.net.URI;
import java.util.Currency;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Simulation-only endpoints to create customer accounts and fund them from a synthetic funding
 * account, so the system can be demonstrated without real money. Disable with
 * {@code settle.simulation.endpoints-enabled=false}.
 */
@RestController
@RequestMapping("/sim/accounts")
@ConditionalOnProperty(name = "settle.simulation.endpoints-enabled", havingValue = "true", matchIfMissing = true)
class SimulationController {

    record OpenAccountRequest(String name, String currency, String overdraftLimit) {}

    record DepositRequest(String amount) {}

    record AccountCreated(long id, String code) {}

    private final Ledger ledger;

    SimulationController(Ledger ledger) {
        this.ledger = ledger;
    }

    @PostMapping
    ResponseEntity<AccountCreated> open(@RequestBody OpenAccountRequest request) {
        Currency currency = Requests.currency(request.currency());
        Money floor = request.overdraftLimit() == null
                ? Money.of(0, currency)
                : Requests.amount(request.overdraftLimit(), currency).negate();
        String code = "CUST-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String name = request.name() == null ? code : request.name();
        Account account = ledger.openAccount(code, name, AccountType.LIABILITY, currency, floor);
        return ResponseEntity.created(URI.create("/accounts/" + account.id()))
                .body(new AccountCreated(account.id().value(), code));
    }

    @PostMapping("/{id}/deposits")
    ResponseEntity<Void> deposit(@PathVariable long id, @RequestBody DepositRequest request) {
        Account account;
        try {
            account = ledger.account(new AccountId(id));
        } catch (LedgerException e) {
            throw new NotFoundException("No account " + id);
        }
        Money amount = Requests.amount(request.amount(), account.currency());
        Account funding = fundingAccount(account.currency());
        ledger.post(JournalEntryRequest.builder("SIMULATED_DEPOSIT", account.currency())
                .description("Synthetic funding for simulation")
                .debit(funding.id(), amount.minorUnits())
                .credit(account.id(), amount.minorUnits())
                .build());
        return ResponseEntity.noContent().build();
    }

    private Account fundingAccount(Currency currency) {
        String code = "SIM-FUNDING-" + currency.getCurrencyCode();
        return ledger.accountByCode(code).orElseGet(() -> {
            try {
                return ledger.openAccount(code, "Simulation funding " + currency, AccountType.EQUITY, currency);
            } catch (LedgerException e) {
                return ledger.accountByCode(code).orElseThrow(() -> e); // lost a creation race
            }
        });
    }
}
