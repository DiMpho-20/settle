package dev.settle.simulator;

import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.InstructionNotReceived;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SimulatorController {

    record Settings(String settleUrl, Long reportDelayMillis) {}

    private final SimulatedBank bank;
    private final InstructionProcessor processor;
    private final SimulatorSettings settings;
    private final StatementWriter statements;
    private final PaymentSender payments;

    /** @param reason why Settle turned it away */
    record Sent(String messageId, String endToEndId, OutgoingPayment.State state, String amount, String creditorAccount, String reason) {

        static Sent of(OutgoingPayment payment) {
            var instruction = payment.instruction();
            var report = payment.outcome() == null ? null : payment.outcome().report();
            return new Sent(instruction.messageId(), instruction.endToEndId(), payment.state(), instruction.amount(),
                    instruction.creditorAccount(), report == null ? null : report.statusReason());
        }
    }

    SimulatorController(SimulatedBank bank, InstructionProcessor processor, SimulatorSettings settings,
                        StatementWriter statements, PaymentSender payments) {
        this.bank = bank;
        this.processor = processor;
        this.settings = settings;
        this.statements = statements;
        this.payments = payments;
    }

    /**
     * Receives an instruction and acknowledges it once it is recorded; the outcome follows later as
     * a status report. A duplicate (same message id) is acknowledged but has no further effect.
     */
    @PostMapping("/instructions")
    ResponseEntity<Map<String, String>> receive(@RequestBody CreditTransferInstruction instruction,
                                                HttpServletResponse response) throws IOException {
        if (!bank.bankCode().equals(instruction.creditorAgent())) {
            return ResponseEntity.badRequest().body(Map.of("error", "not the creditor agent"));
        }
        Behaviour behaviour = settings.behaviourFor(instruction);
        Optional<Boolean> accepted = processor.accept(instruction, behaviour);
        if (behaviour.instructionFault() == Behaviour.InstructionFault.STALL_ANSWER) {
            sendHalfAnAnswer(response, behaviour.hold());
            return null; // the response is already written
        }
        return accepted
                .map(first -> ResponseEntity.accepted().body(Map.of("messageId", instruction.messageId(),
                        "duplicate", Boolean.toString(!first))))
                .orElseGet(() -> ResponseEntity.status(
                        behaviour.instructionFault() == Behaviour.InstructionFault.UNAVAILABLE ? 503 : 504).build());
    }

    /** The status, the headers and the start of the body leave at once. The rest follows after the hold, if anyone still listens. */
    private static void sendHalfAnAnswer(HttpServletResponse response, Duration hold) throws IOException {
        response.setStatus(202);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getOutputStream().print("{\"messageId\":");
        response.flushBuffer();
        InstructionProcessor.pause(hold);
        response.getOutputStream().print("null}");
    }

    /** Status enquiry: the decision, PDNG while undecided, or a 404 naming an instruction never received. */
    @GetMapping("/instructions/{messageId}")
    ResponseEntity<Object> status(@PathVariable String messageId) {
        if (settings.behaviour().enquiriesUnavailable()) {
            return ResponseEntity.status(503).build();
        }
        return bank.statusOf(messageId)
                .map(report -> ResponseEntity.ok((Object) report))
                .orElseGet(() -> ResponseEntity.status(404).body(new InstructionNotReceived(messageId)));
    }

    /** A customer of this bank pays a customer of Settle. Answered once it is recorded; it is sent after that. */
    @PostMapping("/payments")
    ResponseEntity<Object> pay(@RequestBody PaymentSender.Request request) {
        if (settings.behaviour().instructionFault() == Behaviour.InstructionFault.UNAVAILABLE) {
            return ResponseEntity.status(503).build();
        }
        try {
            return ResponseEntity.accepted().body(Sent.of(payments.send(request)));
        } catch (IllegalArgumentException | ArithmeticException e) {
            return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    @GetMapping("/payments/{messageId}")
    ResponseEntity<Sent> payment(@PathVariable String messageId) {
        return bank.sent(messageId).map(payment -> ResponseEntity.ok(Sent.of(payment))).orElse(ResponseEntity.notFound().build());
    }

    /**
     * What the bank booked in a period. 409 while the period is not over, and 410 if the bank has
     * restarted since it began and kept no journal: it no longer knows all of it, and a statement
     * with lines missing would accuse Settle of payments that were never made.
     */
    @GetMapping("/statements")
    ResponseEntity<?> statement(@RequestParam String currency, @RequestParam Instant from,
                                            @RequestParam Instant to) {
        if (settings.behaviour().statementFault() == Behaviour.StatementFault.UNAVAILABLE) {
            return ResponseEntity.status(503).build();
        }
        if (!bank.remembers(from)) {
            return ResponseEntity.status(410).body(Map.of("error", bank.bankCode() + " keeps its books in memory and restarted at "
                    + bank.booksSince() + ", so it cannot say what it booked from " + from));
        }
        return statements.write(currency, from, to)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(409).build());
    }

    @GetMapping("/accounts/{account}")
    ResponseEntity<Map<String, Object>> account(@PathVariable String account) {
        return bank.balanceOf(account)
                .map(balance -> ResponseEntity.ok(Map.<String, Object>of("account", account, "balanceMinorUnits", balance)))
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * @param keepsBooks whether the books survive a restart
     * @param profile what the bank is usually like
     * @param asUsual false while it has been asked to fail
     */
    record About(String bankCode, boolean keepsBooks, Instant booksSince, BankProfile profile, boolean asUsual) {}

    @GetMapping("/about")
    About about() {
        return new About(bank.bankCode(), bank.keepsBooks(), bank.booksSince(), settings.profile(), settings.asUsual());
    }

    /** How often the bank credited this payment from Settle, which should be once or never. */
    @GetMapping("/credits/{endToEndId}")
    Map<String, Object> credits(@PathVariable String endToEndId) {
        return Map.of("endToEndId", endToEndId, "credits", bank.creditsFor(endToEndId));
    }

    @PutMapping("/admin/settings")
    ResponseEntity<Void> settings(@RequestBody Settings update) {
        settings.update(update.settleUrl(), update.reportDelayMillis());
        return ResponseEntity.noContent().build();
    }

    /** Replaces the bank's behaviour. An empty object restores a well-behaved bank. */
    @PutMapping("/admin/behaviour")
    ResponseEntity<Behaviour> behaviour(@RequestBody Behaviour behaviour) {
        settings.behave(behaviour);
        return ResponseEntity.ok(behaviour);
    }

    /** The same for instructions with this reference only. It is forgotten after a quarter of an hour. */
    @PutMapping("/admin/behaviour/references/{reference}")
    ResponseEntity<Behaviour> behaviour(@PathVariable String reference, @RequestBody Behaviour behaviour) {
        settings.behave(reference, behaviour);
        return ResponseEntity.ok(behaviour);
    }

    /** Back to how this bank always is, which its profile says. */
    @DeleteMapping("/admin/behaviour")
    ResponseEntity<Behaviour> usualBehaviour() {
        settings.behave(settings.profile().behaviour());
        return ResponseEntity.ok(settings.behaviour());
    }
}
