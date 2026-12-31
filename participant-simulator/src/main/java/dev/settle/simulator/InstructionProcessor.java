package dev.settle.simulator;

import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.StatusReason;
import dev.settle.messages.TransactionStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Takes an instruction through the bank under the current {@link Behaviour} and reports the outcome. */
@Component
class InstructionProcessor {

    private static final Logger log = LoggerFactory.getLogger(InstructionProcessor.class);

    private final SimulatedBank bank;
    private final StatusReportSender sender;
    private final SimulatorSettings settings;
    private final CrashSwitch crash;

    InstructionProcessor(SimulatedBank bank, StatusReportSender sender, SimulatorSettings settings, CrashSwitch crash) {
        this.bank = bank;
        this.sender = sender;
        this.settings = settings;
        this.crash = crash;
    }

    /** Returns whether this was the first delivery, or empty if the instruction was lost. */
    Optional<Boolean> accept(CreditTransferInstruction instruction, Behaviour behaviour) {
        switch (behaviour.instructionFault()) {
            case UNAVAILABLE -> {
                return Optional.empty();
            }
            case LOSE -> {
                pause(behaviour.hold());
                return Optional.empty();
            }
            case ARRIVE_LATE -> pause(behaviour.hold());
            case CRASH_BEFORE_PROCESSING -> crash.crash("before processing " + instruction.messageId());
            default -> { }
        }
        boolean first = bank.receive(instruction);
        if (first) {
            log.info("Received instruction {} for {}", instruction.messageId(), instruction.endToEndId());
            if (behaviour.processingMillis() == 0) {
                PaymentStatusReport outcome = bank.process(instruction.messageId(), behaviour.rejectReason());
                if (behaviour.instructionFault() == Behaviour.InstructionFault.CRASH_AFTER_PROCESSING) {
                    crash.crash("after processing " + instruction.messageId());
                    return Optional.of(true);
                }
                report(outcome, behaviour, settings.reportDelay());
            } else {
                processLater(instruction, behaviour);
            }
        }
        if (behaviour.instructionFault() == Behaviour.InstructionFault.WITHHOLD_ACK) {
            pause(behaviour.hold());
        }
        return Optional.of(first);
    }

    /** After a crash, finish what was received but never decided. */
    @EventListener(ApplicationReadyEvent.class)
    void resume() {
        for (String messageId : bank.undecided()) {
            report(bank.process(messageId, null), Behaviour.WELL_BEHAVED, settings.reportDelay());
        }
    }

    private void processLater(CreditTransferInstruction instruction, Behaviour behaviour) {
        bank.statusOf(instruction.messageId()).ifPresent(interim -> {
            Duration decision = behaviour.processing();
            Duration delay = behaviour.reorderReports()
                    ? decision.plus(settings.reportDelay()).plusMillis(200) : Duration.ZERO;
            if (behaviour.reportCopies() > 0) {
                sender.sendLater(interim, delay);
            }
        });
        sender.runLater(() -> report(bank.process(instruction.messageId(), behaviour.rejectReason()), behaviour,
                settings.reportDelay()), behaviour.processing());
    }

    private void report(PaymentStatusReport outcome, Behaviour behaviour, Duration delay) {
        for (int copy = 0; copy < behaviour.reportCopies(); copy++) {
            sender.sendLater(outcome, delay);
        }
        if (behaviour.contradictReport()) {
            sender.sendLater(opposite(outcome), delay.plusMillis(200));
        }
    }

    private static PaymentStatusReport opposite(PaymentStatusReport outcome) {
        boolean accepted = outcome.transactionStatus() == TransactionStatus.ACSC;
        return new PaymentStatusReport("RPT-" + UUID.randomUUID(), Instant.now(), outcome.originalMessageId(),
                outcome.originalEndToEndId(), accepted ? TransactionStatus.RJCT : TransactionStatus.ACSC,
                accepted ? StatusReason.NARRATIVE : null, "simulated contradiction");
    }

    static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
