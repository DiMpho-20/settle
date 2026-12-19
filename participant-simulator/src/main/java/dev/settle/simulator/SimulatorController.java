package dev.settle.simulator;

import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.PaymentStatusReport;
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
    private final StatusReportSender sender;
    private final SimulatorSettings settings;

    SimulatorController(SimulatedBank bank, StatusReportSender sender, SimulatorSettings settings) {
        this.bank = bank;
        this.sender = sender;
        this.settings = settings;
    }

    /**
     * Receives an instruction and acknowledges it immediately; the outcome follows later as a
     * status report. A duplicate (same message id) is acknowledged but has no further effect.
     */
    @PostMapping("/instructions")
    ResponseEntity<Map<String, String>> receive(@RequestBody CreditTransferInstruction instruction) {
        if (!bank.bankCode().equals(instruction.creditorAgent())) {
            return ResponseEntity.badRequest().body(Map.of("error", "not the creditor agent"));
        }
        SimulatedBank.Result result = bank.receive(instruction);
        if (result.firstDelivery()) {
            sender.sendLater(result.report());
        }
        return ResponseEntity.accepted().body(Map.of("messageId", instruction.messageId(),
                "duplicate", Boolean.toString(!result.firstDelivery())));
    }

    /** Status enquiry for one instruction (used for timeout handling from Phase 5). */
    @GetMapping("/instructions/{messageId}")
    ResponseEntity<PaymentStatusReport> status(@PathVariable String messageId) {
        return ResponseEntity.of(bank.statusOf(messageId));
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
}
