package dev.settle.core.api;

import dev.settle.core.console.Page;
import dev.settle.core.console.PaymentBrowser;
import dev.settle.core.idempotency.IdempotencyService;
import dev.settle.core.idempotency.StoredResponse;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.AccountGate;
import dev.settle.core.payments.Beneficiary;
import dev.settle.core.payments.InTransitGate;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.payments.PaymentState;
import dev.settle.core.payments.PaymentValidationException;
import dev.settle.core.payments.SubmitPayment;
import dev.settle.core.security.GuestAccounts;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import java.util.Collection;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** Payments API. Contract: docs/design/payments-api.md. */
@RestController
@RequestMapping("/payments")
class PaymentController {

    private static final Logger log = LoggerFactory.getLogger(PaymentController.class);
    static final String SCOPE = "POST /payments";

    private final PaymentService payments;
    private final IdempotencyService idempotency;
    private final AccountGate accounts;
    private final InTransitGate gate;
    private final JsonMapper json;
    private final PaymentBrowser browser;
    private final GuestAccounts guests;
    private final Counter replays;

    PaymentController(PaymentService payments, IdempotencyService idempotency, AccountGate accounts, InTransitGate gate, JsonMapper json,
                      PaymentBrowser browser, GuestAccounts guests, MeterRegistry metrics) {
        this.browser = browser;
        this.guests = guests;
        this.payments = payments;
        this.idempotency = idempotency;
        this.accounts = accounts;
        this.gate = gate;
        this.json = json;
        this.replays = Counter.builder("settle.idempotency.replays")
                .description("Payment requests answered with the response of an earlier one").register(metrics);
    }

    /**
     * Submits a payment at most once per Idempotency-Key. A retry with the same key and body
     * returns the original response unchanged, marked {@code Idempotent-Replayed: true}.
     */
    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> submit(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody PaymentRequest request, HttpServletRequest caller) {
        String key = Requests.idempotencyKey(idempotencyKey);
        SubmitPayment command = toCommand(request);
        // The same answer as for an account that does not exist.
        for (AccountId account : command.payee() == null ? List.of(command.payer()) : List.of(command.payer(), command.payee())) {
            if (!guests.mayUse(caller, account.value())) {
                throw new PaymentValidationException("account " + account + " does not exist");
            }
        }

        Supplier<StoredResponse> once = () -> idempotency.execute(SCOPE, key, command.fingerprint(), beforeV14(command), () -> {
            Payment payment = payments.submit(command);
            // 201 when the outcome is final; 202 while an off-us payment is still in flight.
            int status = payment.state().isTerminal() ? 201 : 202;
            return StoredResponse.of(status, json.writeValueAsString(PaymentResponse.from(payment)), payment.id().toString());
        });
        StoredResponse response = accounts.enter(command.payer(), command.payee(),
                () -> command.beneficiary() == null ? once.get() : gate.enter(once));

        if (response.replayed()) {
            replays.increment();
        } else {
            log.info("Payment {} submitted, answered with {}", response.resourceId(), response.status());
        }
        return ResponseEntity.status(response.status())
                .contentType(MediaType.APPLICATION_JSON)
                .location(URI.create("/payments/" + response.resourceId()))
                .header("Idempotent-Replayed", Boolean.toString(response.replayed()))
                .body(response.body());
    }

    private IdempotencyService.BeforeV14 beforeV14(SubmitPayment command) {
        return new IdempotencyService.BeforeV14(command.legacyFingerprint(), id -> paymentId(id).flatMap(payments::find)
                .map(made -> new SubmitPayment(made.payer(), made.payee(), made.beneficiary(), made.amount(), made.reference()).fingerprint()));
    }

    private static Optional<UUID> paymentId(String id) {
        try {
            return Optional.of(UUID.fromString(id));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * Payments page by page, the newest first. {@code state} can be given several times, and
     * {@code reference} is how it begins. A guest may look for accounts and references only among the
     * payments of their own accounts, because a hit would say something about somebody else.
     */
    @GetMapping
    Page<PaymentBrowser.Listed> list(@RequestParam(required = false) Set<PaymentState> state,
                                     @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                                     @RequestParam(required = false) Long payerAccountId, @RequestParam(required = false) Long payeeAccountId,
                                     @RequestParam(required = false) Long accountId,
                                     @RequestParam(required = false) String bank, @RequestParam(required = false) String reference,
                                     @RequestParam(defaultValue = "newest") Order order,
                                     @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "25") int limit,
                                     HttpServletRequest request) {
        Requests.period(from, to);
        String beginning = reference == null || reference.isBlank() ? null : reference;
        List<Long> own = guests.limitedTo(request);
        boolean personal = payerAccountId != null || payeeAccountId != null || accountId != null || beginning != null;
        Collection<Long> of = own == null || !personal ? null : own;
        if (accountId != null) {
            of = own == null || own.contains(accountId) ? List.of(accountId) : List.of();
        }
        Page<PaymentBrowser.Listed> page = browser.find(new PaymentBrowser.Filter(state, from, to, payerAccountId, payeeAccountId, bank,
                beginning, of, order == Order.oldest), cursor, Requests.pageSize(limit));
        return own == null ? page : new Page<>(page.items().stream().map(payment -> GuestView.of(payment, own)).toList(), page.next());
    }

    /** As it is written in the address. */
    enum Order { newest, oldest }

    @GetMapping("/{id}")
    PaymentResponse get(@PathVariable UUID id) {
        return payments.find(id)
                .map(PaymentResponse::from)
                .orElseThrow(() -> new NotFoundException("No payment " + id));
    }

    static SubmitPayment toCommand(PaymentRequest request) {
        Currency currency = Requests.currency(request.currency());
        Money amount = Requests.amount(request.amount(), currency);
        AccountId payer = new AccountId(Requests.required(request.payerAccountId(), "payerAccountId"));
        if (request.beneficiary() != null) {
            if (request.payeeAccountId() != null) {
                throw new BadRequestException("give either payeeAccountId or beneficiary, not both");
            }
            var b = request.beneficiary();
            if (b.bankCode() == null || b.accountNumber() == null) {
                throw new BadRequestException("beneficiary needs bankCode and accountNumber");
            }
            return SubmitPayment.offUs(payer, new Beneficiary(b.bankCode(), b.accountNumber(), b.name()), amount,
                    request.reference());
        }
        return new SubmitPayment(
                payer,
                new AccountId(Requests.required(request.payeeAccountId(), "payeeAccountId")),
                amount,
                request.reference());
    }
}
