package dev.settle.core.api;

import dev.settle.core.console.IncomingConsole;
import dev.settle.core.idempotency.IdempotencyService;
import dev.settle.core.idempotency.StoredResponse;
import dev.settle.core.incoming.ReturnIncoming;
import dev.settle.core.payments.Fingerprint;
import dev.settle.core.security.Guests;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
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

/** For operators: payments that other banks sent, and what became of them. Contract: docs/design/incoming-payments.md. */
@RestController
@RequestMapping("/ops/incoming-payments")
class IncomingPaymentController {

    static final int MAX_ROWS = 50;

    static final String RETURN_SCOPE = "POST /ops/incoming-payments/{id}/return";

    record ReturnRequest(String operator, String reason) {}

    private final IncomingConsole incoming;
    private final ReturnIncoming returns;
    private final IdempotencyService idempotency;
    private final JsonMapper json;

    IncomingPaymentController(IncomingConsole incoming, ReturnIncoming returns, IdempotencyService idempotency, JsonMapper json) {
        this.incoming = incoming;
        this.returns = returns;
        this.idempotency = idempotency;
        this.json = json;
    }

    /**
     * Sends a credited payment back to where it came from, as a payment of its own: 202 while the other
     * bank has not confirmed it, 201 if it failed at once. 409 if it was never credited or is being or has
     * been returned.
     */
    @PostMapping(path = "/{id}/return", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> sendBack(@PathVariable UUID id, @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                                    @RequestBody ReturnRequest request, Principal login) {
        String key = Requests.idempotencyKey(idempotencyKey);
        var by = Requests.justification(login, request.operator(), request.reason());
        StoredResponse response = returns.enter(id, () -> idempotency.execute(RETURN_SCOPE, key, Fingerprint.of(id, by.operator(), by.reason()), () -> {
            ReturnIncoming.Return made = returns.request(id, by).orElseThrow(() -> new NotFoundException("No incoming payment " + id));
            return StoredResponse.of(made.state() == ReturnIncoming.State.PENDING ? 202 : 201, json.writeValueAsString(made), made.paymentId().toString());
        })).orElseThrow(() -> new NotFoundException("No incoming payment " + id));
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotent-Replayed", Boolean.toString(response.replayed())).body(response.body());
    }

    /** Newest first (at most 50). {@code reference} finds the ones a bank calls by this message id or reference. */
    @GetMapping
    List<IncomingConsole.Incoming> payments(@RequestParam(required = false) String reference, Principal caller) {
        return (reference == null ? incoming.latest(MAX_ROWS) : incoming.named(reference.strip(), MAX_ROWS)).stream()
                .map(payment -> Guests.isGuest(caller) ? GuestView.of(payment) : payment).toList();
    }

    @GetMapping("/{id}")
    IncomingConsole.History history(@PathVariable UUID id, Principal caller) {
        return incoming.history(id).map(history -> Guests.isGuest(caller) ? GuestView.of(history) : history)
                .orElseThrow(() -> new NotFoundException("No incoming payment " + id));
    }
}
