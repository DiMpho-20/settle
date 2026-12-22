package dev.settle.simulator;

import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.InstructionNotReceived;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SimulatorController {

    record Settings(String settleUrl, Long reportDelayMillis) {}

    private final SimulatedBank bank;
    private final InstructionProcessor processor;
    private final SimulatorSettings settings;

    SimulatorController(SimulatedBank bank, InstructionProcessor processor, SimulatorSettings settings) {
        this.bank = bank;
        this.processor = processor;
        this.settings = settings;
    }

    /**
     * Receives an instruction and acknowledges it once it is recorded; the outcome follows later as
     * a status report. A duplicate (same message id) is acknowledged but has no further effect.
     */
    @PostMapping("/instructions")
    ResponseEntity<Map<String, String>> receive(@RequestBody CreditTransferInstruction instruction) {
        if (!bank.bankCode().equals(instruction.creditorAgent())) {
            return ResponseEntity.badRequest().body(Map.of("error", "not the creditor agent"));
        }
        return processor.accept(instruction)
                .map(first -> ResponseEntity.accepted().body(Map.of("messageId", instruction.messageId(),
                        "duplicate", Boolean.toString(!first))))
                .orElseGet(() -> ResponseEntity.status(504).build());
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

    @GetMapping("/accounts/{account}")
    ResponseEntity<Map<String, Object>> account(@PathVariable String account) {
        return bank.balanceOf(account)
                .map(balance -> ResponseEntity.ok(Map.<String, Object>of("account", account, "balanceMinorUnits", balance)))
                .orElse(ResponseEntity.notFound().build());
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
}
