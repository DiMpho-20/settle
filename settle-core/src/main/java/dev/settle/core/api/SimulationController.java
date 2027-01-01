package dev.settle.core.api;

import dev.settle.core.idempotency.IdempotencyService;
import dev.settle.core.idempotency.StoredResponse;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.AccountGate;
import dev.settle.core.payments.Fingerprint;
import dev.settle.core.payments.PaymentValidationException;
import dev.settle.core.security.GuestAccounts;
import dev.settle.core.security.Guests;
import dev.settle.core.simulation.SyntheticMoney;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.net.URI;
import java.util.Currency;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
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

    static final String DEPOSIT_SCOPE = "POST /sim/accounts/{id}/deposits";
    static final int MAX_NAME = 140;
    static final BigDecimal MOST_FOR_A_GUEST = new BigDecimal("10000");

    private final Ledger ledger;
    private final SyntheticMoney money;
    private final IdempotencyService idempotency;
    private final AccountGate gate;
    private final GuestAccounts guests;

    SimulationController(Ledger ledger, SyntheticMoney money, IdempotencyService idempotency, AccountGate gate, GuestAccounts guests) {
        this.guests = guests;
        this.ledger = ledger;
        this.money = money;
        this.idempotency = idempotency;
        this.gate = gate;
    }

    @PostMapping
    ResponseEntity<AccountCreated> open(@RequestBody OpenAccountRequest request, HttpServletRequest caller) {
        Currency currency = Requests.currency(request.currency());
        if (request.name() != null && (request.name().isBlank() || request.name().length() > MAX_NAME)) {
            throw new BadRequestException("name must be 1-" + MAX_NAME + " characters that are not all spaces; leave it out to use the account's code");
        }
        Money floor = request.overdraftLimit() == null
                ? Money.of(0, currency)
                : Requests.amount(request.overdraftLimit(), currency).negate();
        if (!guests.mayOpenAnother(caller)) {
            throw new PaymentValidationException("a guest can open only so many accounts; sign in to open more");
        }
        if (Guests.isGuest(caller.getUserPrincipal()) && request.overdraftLimit() != null) {
            throw new PaymentValidationException("a guest's account cannot have an overdraft");
        }
        Account account = money.openCustomer(request.name(), currency, floor);
        guests.opened(caller, account.id().value());
        return ResponseEntity.created(URI.create("/accounts/" + account.id()))
                .body(new AccountCreated(account.id().value(), account.code()));
    }

    /**
     * Adds synthetic money to a customer's account, at most once per Idempotency-Key. Settle's own
     * accounts are refused, see {@link SyntheticMoney#deposit}.
     */
    @PostMapping("/{id}/deposits")
    ResponseEntity<Void> deposit(@PathVariable long id,
                                 @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                                 @RequestBody DepositRequest request, HttpServletRequest caller) {
        String key = Requests.idempotencyKey(idempotencyKey);
        if (!guests.mayUse(caller, id)) {
            throw new NotFoundException("No account " + id);
        }
        Account account;
        try {
            account = ledger.account(new AccountId(id));
        } catch (LedgerException e) {
            throw new NotFoundException("No account " + id);
        }
        Money amount = Requests.amount(request.amount(), account.currency());
        if (amount.minorUnits() == 0) {
            throw new PaymentValidationException("amount must be more than zero");
        }
        if (Guests.isGuest(caller.getUserPrincipal()) && amount.toMajorUnits().compareTo(MOST_FOR_A_GUEST) > 0) {
            throw new PaymentValidationException("a guest can deposit at most " + MOST_FOR_A_GUEST + " at once");
        }
        StoredResponse response = gate.enterDeposit(account.id(), () -> idempotency.execute(DEPOSIT_SCOPE, key,
                Fingerprint.of(account.id().value(), amount.minorUnits(), amount.currency().getCurrencyCode()), () -> {
                    money.deposit(account, amount);
                    return StoredResponse.of(204, "", Long.toString(account.id().value()));
                }));
        return ResponseEntity.status(response.status())
                .header("Idempotent-Replayed", Boolean.toString(response.replayed())).build();
    }
}
