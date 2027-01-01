package dev.settle.core.api;

import dev.settle.core.console.CustomerStatement;
import dev.settle.core.customers.Customer;
import dev.settle.core.customers.Customers;
import dev.settle.core.customers.SignUpSettings;
import dev.settle.core.idempotency.IdempotencyService;
import dev.settle.core.idempotency.StoredResponse;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.AccountGate;
import dev.settle.core.payments.Beneficiary;
import dev.settle.core.payments.InTransitGate;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.payments.PaymentValidationException;
import dev.settle.core.payments.SubmitPayment;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.security.LoginThrottle;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * All that a customer can do. Whose account it is comes from the login and never from the request, so
 * there is no number to replace with somebody else's. See ADR-0031.
 */
@RestController
@RequestMapping("/me")
class MyAccountController {

    record Bank(String code, String name) {}

    record Me(String firstName, String accountNumber, String balance, String currency, List<Bank> banks) {}

    /** @param bank null or Settle's own code for somebody with an account here */
    record Send(String bank, String accountNumber, String amount) {}

    record Sent(UUID id, String state, String amount, String rejectionReason) {}

    record Deletion(String password) {

        @Override
        public String toString() {
            return "Deletion";
        }
    }

    private final Customers customers;
    private final CustomerStatement statement;
    private final Ledger ledger;
    private final ParticipantRegistry banks;
    private final PaymentService payments;
    private final IdempotencyService idempotency;
    private final AccountGate accounts;
    private final InTransitGate gate;
    private final SignUpSettings settings;
    private final LoginThrottle attempts;
    private final JsonMapper json;
    private final Clock clock;

    MyAccountController(Customers customers, CustomerStatement statement, Ledger ledger, ParticipantRegistry banks,
                        PaymentService payments, IdempotencyService idempotency, AccountGate accounts, InTransitGate gate,
                        SignUpSettings settings, LoginThrottle attempts, JsonMapper json, Clock clock) {
        this.customers = customers;
        this.statement = statement;
        this.ledger = ledger;
        this.banks = banks;
        this.payments = payments;
        this.idempotency = idempotency;
        this.accounts = accounts;
        this.gate = gate;
        this.settings = settings;
        this.attempts = attempts;
        this.json = json;
        this.clock = clock;
    }

    @GetMapping
    Me me(Principal login) {
        Customer me = signedIn(login);
        Money balance = ledger.balance(me.account().id()).holderAmount();
        return new Me(me.firstName(), me.account().code(), balance.toMajorUnits().toPlainString(), balance.currency().getCurrencyCode(),
                banks.all().stream().map(bank -> new Bank(bank.code(), bank.name())).toList());
    }

    @GetMapping("/payments")
    List<CustomerStatement.Line> payments(Principal login) {
        return statement.of(signedIn(login));
    }

    /**
     * Sends money at most once per Idempotency-Key, like {@code POST /payments} and through the same service.
     * Each customer has keys of their own: one who sends another's key does not get the other's answer.
     */
    @PostMapping(path = "/payments", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> send(Principal login, @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                                @RequestBody Send request) {
        Customer me = signedIn(login);
        String key = Requests.idempotencyKey(idempotencyKey);
        SubmitPayment command = command(me, request);
        Supplier<StoredResponse> once = () -> idempotency.execute("POST /me/payments " + me.id(), key, command.fingerprint(), () -> {
            if (payments.countSince(command.payer(), clock.instant().minus(Duration.ofDays(1))) >= settings.paymentsPerDay()) {
                throw new TooManyRequestsException("too-many-payments",
                        "you have made " + settings.paymentsPerDay() + " payments in the last 24 hours, which is the most you can make", Duration.ofHours(1));
            }
            Payment made = payments.submit(command);
            return StoredResponse.of(made.state().isTerminal() ? 201 : 202, json.writeValueAsString(new Sent(made.id(), made.state().name(),
                    made.amount().toMajorUnits().toPlainString(), made.rejectionReason())), made.id().toString());
        });
        StoredResponse response = accounts.enter(command.payer(), command.payee(),
                () -> command.beneficiary() == null ? once.get() : gate.enter(once));
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotent-Replayed", Boolean.toString(response.replayed())).body(response.body());
    }

    /** Deletes the customer's name, email and password and ends their sessions. Wrong passwords count as failed logins. */
    @PostMapping("/deletion")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Principal login, @RequestBody Deletion request, HttpServletRequest from) {
        Customer me = signedIn(login);
        Duration pause = attempts.begin(from.getRemoteAddr());
        if (!pause.isZero()) {
            throw new TooManyRequestsException("too-many-failed-logins", "too many wrong passwords from this address", pause.plusMillis(999));
        }
        try {
            if (!customers.hasPassword(me.id(), request.password())) {
                attempts.failed(from.getRemoteAddr());
                throw new PaymentValidationException("That is not your password.");
            }
        } finally {
            attempts.ended(from.getRemoteAddr());
        }
        customers.delete(me);
        HttpSession session = from.getSession(false);
        if (session != null) {
            session.invalidate();
        }
    }

    private SubmitPayment command(Customer me, Send request) {
        String number = request.accountNumber() == null ? "" : request.accountNumber().strip().toUpperCase(Locale.ROOT);
        if (number.isEmpty()) {
            throw new BadRequestException("accountNumber is required");
        }
        Money amount = Requests.amount(request.amount(), Customers.CURRENCY);
        if (request.bank() != null && !request.bank().equals(banks.ownBankCode())) {
            // No name and no reference: a customer's payment has no room for words about a person.
            return SubmitPayment.offUs(me.account().id(), new Beneficiary(request.bank(), number, null), amount, null);
        }
        Account payee = ledger.accountByCode(number)
                .filter(account -> account.code().startsWith(PaymentService.CUSTOMER_ACCOUNT_PREFIX) && account.currency().equals(Customers.CURRENCY))
                .orElseThrow(() -> new PaymentValidationException("Nobody at Settle has the account number " + number + "."));
        return new SubmitPayment(me.account().id(), payee.id(), amount, null);
    }

    /** Without a login there is nobody to be. The same goes for a session that outlived its customer. */
    private Customer signedIn(Principal login) {
        if (login == null) {
            throw new UnauthorizedException("Log in first");
        }
        try {
            return customers.find(UUID.fromString(login.getName())).orElseThrow(() -> new UnauthorizedException("This account no longer exists"));
        } catch (IllegalArgumentException e) {
            throw new UnauthorizedException("This is not a customer's login");
        }
    }
}
