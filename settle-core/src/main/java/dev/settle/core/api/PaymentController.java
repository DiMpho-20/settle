package dev.settle.core.api;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.payments.SubmitPayment;
import java.net.URI;
import java.util.Currency;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Payments API. Contract: docs/design/payments-api.md. */
@RestController
@RequestMapping("/payments")
class PaymentController {

    private final PaymentService payments;

    PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping
    ResponseEntity<PaymentResponse> submit(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody PaymentRequest request) {
        Requests.idempotencyKey(idempotencyKey);
        Payment payment = payments.submitOnUs(toCommand(request));
        return ResponseEntity.created(URI.create("/payments/" + payment.id())).body(PaymentResponse.from(payment));
    }

    @GetMapping("/{id}")
    PaymentResponse get(@PathVariable UUID id) {
        return payments.find(id)
                .map(PaymentResponse::from)
                .orElseThrow(() -> new NotFoundException("No payment " + id));
    }

    static SubmitPayment toCommand(PaymentRequest request) {
        Currency currency = Requests.currency(request.currency());
        Money amount = Requests.amount(request.amount(), currency);
        return new SubmitPayment(
                new AccountId(Requests.required(request.payerAccountId(), "payerAccountId")),
                new AccountId(Requests.required(request.payeeAccountId(), "payeeAccountId")),
                amount,
                request.reference());
    }
}
