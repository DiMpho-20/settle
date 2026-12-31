package dev.settle.core.api;

import dev.settle.core.console.IncomingConsole;
import dev.settle.core.security.Guests;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** For operators: payments that other banks sent, and what became of them. Contract: docs/design/incoming-payments.md. */
@RestController
@RequestMapping("/ops/incoming-payments")
class IncomingPaymentController {

    static final int MAX_ROWS = 50;

    private final IncomingConsole incoming;

    IncomingPaymentController(IncomingConsole incoming) {
        this.incoming = incoming;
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
