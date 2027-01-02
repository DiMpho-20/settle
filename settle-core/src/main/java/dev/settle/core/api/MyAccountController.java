package dev.settle.core.api;

import dev.settle.core.console.CustomerStatement;
import dev.settle.core.console.IncomingConsole;
import dev.settle.core.console.LedgerEntry;
import dev.settle.core.console.OperatorConsole;
import dev.settle.core.console.Page;
import dev.settle.core.console.PaymentEvent;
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
import dev.settle.core.payments.Fingerprint;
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
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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

    /** @param onItsWay what has left the account and could still come back */
    record Me(String firstName, String email, Instant since, String accountNumber, String balance, String onItsWay, String currency,
              List<Bank> banks) {}

    /**
     * @param bank null or Settle's own code for somebody with an account here
     * @param note for the customer alone; neither the other side nor an operator sees it
     */
    record Send(String bank, String accountNumber, String amount, String note) {}

    record Sent(UUID id, String state, String amount, String rejectionReason) {}

    /** @param entries what moved in the ledger, without the names of others */
    record Details(CustomerStatement.Line payment, List<PaymentEvent> events, List<LedgerEntry> entries) {}

    record NewPassword(String password, String newPassword) {

        @Override
        public String toString() {
            return "NewPassword";
        }
    }

    record Deletion(String password) {

        @Override
        public String toString() {
            return "Deletion";
        }
    }

    private static final int MAX_NOTE_LENGTH = 140;

    private final Customers customers;
    private final CustomerStatement statement;
    private final OperatorConsole outgoing;
    private final IncomingConsole incoming;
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

    MyAccountController(Customers customers, CustomerStatement statement, OperatorConsole outgoing, IncomingConsole incoming,
                        Ledger ledger, ParticipantRegistry banks,
                        PaymentService payments, IdempotencyService idempotency, AccountGate accounts, InTransitGate gate,
                        SignUpSettings settings, LoginThrottle attempts, JsonMapper json, Clock clock) {
        this.customers = customers;
        this.statement = statement;
        this.outgoing = outgoing;
        this.incoming = incoming;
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
        return new Me(me.firstName(), me.email(), me.since(), me.account().code(), balance.toMajorUnits().toPlainString(),
                statement.onItsWay(me).toMajorUnits().toPlainString(), balance.currency().getCurrencyCode(),
                banks.all().stream().map(bank -> new Bank(bank.code(), bank.name())).toList());
    }

    @GetMapping("/payments")
    Page<CustomerStatement.Line> payments(Principal login, @RequestParam(defaultValue = "ALL") CustomerStatement.Show show,
                                          @RequestParam(required = false) String search, @RequestParam(required = false) String cursor,
                                          @RequestParam(defaultValue = "25") int limit) {
        return statement.payments(signedIn(login), show, search, cursor, Requests.pageSize(limit));
    }

    /** One of the customer's payments with what happened to it. Anybody else's is as if it did not exist. */
    @GetMapping("/payments/{id}")
    Details payment(Principal login, @PathVariable UUID id) {
        Customer me = signedIn(login);
        CustomerStatement.Line mine = statement.payments(me, List.of(id)).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("You have no payment " + id));
        return outgoing.history(id).map(all -> new Details(mine, GuestView.of(all).events(), entries(all.entries(), me)))
                .or(() -> incoming.history(id).map(all -> new Details(mine, all.events().stream()
                        .map(event -> new PaymentEvent(event.at(), PaymentEvent.Kind.STATE, event.what(), null, null, null, null)).toList(),
                        entries(all.entries(), me))))
                .orElseThrow(() -> new NotFoundException("You have no payment " + id)); // the pretend money, which nobody paid
    }

    /** What the ledger has moved on the customer's account, newest first, with the balance after each movement. */
    @GetMapping("/statement")
    Page<CustomerStatement.Movement> statement(Principal login, @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                                               @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "25") int limit) {
        Requests.period(from, to);
        return statement.movements(signedIn(login), from, to, cursor, Requests.pageSize(limit));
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
        String note = note(request.note());
        Supplier<StoredResponse> once = () -> idempotency.execute("POST /me/payments " + me.id(), key, fingerprint(command, note), () -> {
            if (payments.countSince(command.payer(), clock.instant().minus(Duration.ofDays(1))) >= settings.paymentsPerDay()) {
                throw new TooManyRequestsException("too-many-payments",
                        "you have made " + settings.paymentsPerDay() + " payments in the last 24 hours, which is the most you can make", Duration.ofHours(1));
            }
            Payment made = payments.submit(command);
            if (note != null) {
                customers.note(me, made.id(), note);
            }
            return StoredResponse.of(made.state().isTerminal() ? 201 : 202, json.writeValueAsString(new Sent(made.id(), made.state().name(),
                    made.amount().toMajorUnits().toPlainString(), made.rejectionReason())), made.id().toString());
        });
        StoredResponse response = accounts.enter(command.payer(), command.payee(),
                () -> command.beneficiary() == null ? once.get() : gate.enter(once));
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotent-Replayed", Boolean.toString(response.replayed())).body(response.body());
    }

    /** Changes the password and signs the customer out everywhere else. */
    @PostMapping("/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void changePassword(Principal login, @RequestBody NewPassword request, HttpServletRequest from) {
        Customer me = signedIn(login);
        confirm(me, request.password(), from);
        customers.changePassword(me, request.newPassword() == null ? "" : request.newPassword(), from.getSession().getId());
    }

    /** Deletes the customer's name, email, notes and password and ends their sessions. Wrong passwords count as failed logins. */
    @PostMapping("/deletion")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Principal login, @RequestBody Deletion request, HttpServletRequest from) {
        Customer me = signedIn(login);
        confirm(me, request.password(), from);
        customers.delete(me);
        HttpSession session = from.getSession(false);
        if (session != null) {
            session.invalidate();
        }
    }

    /** The session could be somebody else's who found the page open. Wrong answers count as failed logins. */
    private void confirm(Customer me, String password, HttpServletRequest from) {
        Duration pause = attempts.begin(from.getRemoteAddr());
        if (!pause.isZero()) {
            throw new TooManyRequestsException("too-many-failed-logins", "too many wrong passwords from this address", pause.plusMillis(999));
        }
        try {
            if (!customers.hasPassword(me.id(), password)) {
                attempts.failed(from.getRemoteAddr());
                throw new PaymentValidationException("That is not your password.");
            }
        } finally {
            attempts.ended(from.getRemoteAddr());
        }
    }

    private static String note(String text) {
        String note = text == null || text.isBlank() ? null : text.strip();
        if (note != null && note.length() > MAX_NOTE_LENGTH) {
            throw new PaymentValidationException("The note can have at most " + MAX_NOTE_LENGTH + " characters.");
        }
        return note;
    }

    /** The same key with another note is another request. Without a note it is what it was before there were notes. */
    private static String fingerprint(SubmitPayment command, String note) {
        return note == null ? command.fingerprint() : Fingerprint.of(command.fingerprint(), note);
    }

    private static List<LedgerEntry> entries(List<LedgerEntry> entries, Customer me) {
        return entries.stream().map(entry -> GuestView.of(entry, me.account().code())).toList();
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
