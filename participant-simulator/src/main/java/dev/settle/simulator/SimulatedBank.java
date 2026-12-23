package dev.settle.simulator;

import dev.settle.messages.BankStatement;
import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.StatusReason;
import dev.settle.messages.TransactionStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The simulated bank's books: its beneficiary accounts, the instructions it has received and what
 * it decided about each.
 *
 * <p>It makes two promises Settle relies on. An instruction has one effect however often it
 * arrives, and an instruction that first arrives at or after its expiry is never credited. Both
 * hold across a crash when a journal file is configured ({@link BankJournal}). How the bank
 * misbehaves on the network ({@link Behaviour}) never changes these books.
 */
@Component
public class SimulatedBank {

    private final String bankCode;
    private final BankJournal journal;
    private final Map<String, Long> balances = new HashMap<>();
    private final Map<String, CreditTransferInstruction> pending = new LinkedHashMap<>();
    private final Map<String, PaymentStatusReport> decided = new HashMap<>();
    private final List<BankStatement.Entry> booked = new ArrayList<>();

    SimulatedBank(SimulatorProperties properties, BankJournal journal) {
        this.bankCode = properties.bankCode();
        this.journal = journal;
        properties.accounts().forEach(account -> balances.put(account, 0L));
        journal.recovered().forEach(this::replay);
    }

    public String bankCode() {
        return bankCode;
    }

    /** Records the instruction unless it was seen before. Returns whether this was the first delivery. */
    public synchronized boolean receive(CreditTransferInstruction instruction) {
        String id = instruction.messageId();
        if (pending.containsKey(id) || decided.containsKey(id)) {
            return false;
        }
        if (instruction.expiredAt(Instant.now())) {
            // Decided on arrival: expiry is about when the instruction got here, not when it is processed.
            decide(report(instruction, TransactionStatus.RJCT, StatusReason.EXPIRED,
                    "arrived after " + instruction.expiryDateTime()));
            return true;
        }
        journal.received(instruction);
        pending.put(id, instruction);
        return true;
    }

    /**
     * Decides a received instruction, crediting the beneficiary if it is accepted. Deciding again
     * returns the first decision.
     *
     * @param forcedRejection status reason to reject with whatever the instruction says, or null
     */
    public synchronized PaymentStatusReport process(String messageId, String forcedRejection) {
        CreditTransferInstruction instruction = pending.get(messageId);
        if (instruction == null) {
            return Optional.ofNullable(decided.get(messageId))
                    .orElseThrow(() -> new IllegalArgumentException("never received " + messageId));
        }
        PaymentStatusReport report = forcedRejection == null ? assess(instruction)
                : report(instruction, TransactionStatus.RJCT, forcedRejection, "simulated rejection");
        decide(report);
        if (report.transactionStatus() == TransactionStatus.ACSC) {
            credit(instruction, report);
        }
        pending.remove(messageId);
        return report;
    }

    /**
     * What the bank knows about an instruction: its decision, PDNG while undecided, or empty if it
     * never arrived. A decision is always the same report, with the same message id. Each PDNG is a
     * new message, because it is only true at the time it is given.
     */
    public synchronized Optional<PaymentStatusReport> statusOf(String messageId) {
        CreditTransferInstruction waiting = pending.get(messageId);
        if (waiting != null) {
            return Optional.of(report(waiting, TransactionStatus.PDNG, null, null));
        }
        return Optional.ofNullable(decided.get(messageId));
    }

    /**
     * Every credit booked from {@code from} up to but not including {@code to}. Empty while that
     * period is not over by the bank's own clock, because more could still be booked in it.
     */
    public synchronized Optional<List<BankStatement.Entry>> bookedBetween(Instant from, Instant to) {
        if (Instant.now().isBefore(to)) {
            return Optional.empty();
        }
        return Optional.of(booked.stream()
                .filter(entry -> !entry.bookingDateTime().isBefore(from) && entry.bookingDateTime().isBefore(to))
                .toList());
    }

    /** Instructions received but not decided, for example because the bank crashed in between. */
    synchronized List<String> undecided() {
        return List.copyOf(pending.keySet());
    }

    public synchronized Optional<Long> balanceOf(String account) {
        return Optional.ofNullable(balances.get(account));
    }

    private PaymentStatusReport assess(CreditTransferInstruction instruction) {
        if (!balances.containsKey(instruction.creditorAccount())) {
            return report(instruction, TransactionStatus.RJCT, StatusReason.INCORRECT_ACCOUNT_NUMBER,
                    "no account " + instruction.creditorAccount() + " at " + bankCode);
        }
        if (!"ZAR".equals(instruction.currency())) {
            return report(instruction, TransactionStatus.RJCT, StatusReason.NARRATIVE, "only ZAR is supported");
        }
        return report(instruction, TransactionStatus.ACSC, null, null);
    }

    private void decide(PaymentStatusReport report) {
        journal.decided(report);
        decided.put(report.originalMessageId(), report);
    }

    /** Books the credit at the time of the decision, so that a recovered bank produces the same statement. */
    private void credit(CreditTransferInstruction instruction, PaymentStatusReport decision) {
        long minorUnits = new BigDecimal(instruction.amount()).movePointRight(2).longValueExact();
        balances.merge(instruction.creditorAccount(), minorUnits, Long::sum);
        booked.add(new BankStatement.Entry(bankCode + "-" + (booked.size() + 1), instruction.messageId(),
                instruction.endToEndId(), instruction.amount(), instruction.creditorAccount(), decision.creationDateTime()));
    }

    private void replay(BankJournal.Line line) {
        if (line.received() != null) {
            pending.put(line.received().messageId(), line.received());
            return;
        }
        PaymentStatusReport report = line.decided();
        decided.put(report.originalMessageId(), report);
        CreditTransferInstruction instruction = pending.remove(report.originalMessageId());
        if (report.transactionStatus() == TransactionStatus.ACSC) {
            credit(instruction, report);
        }
    }

    static PaymentStatusReport report(CreditTransferInstruction instruction, TransactionStatus status,
                                      String reason, String info) {
        return new PaymentStatusReport("RPT-" + UUID.randomUUID(), Instant.now(), instruction.messageId(),
                instruction.endToEndId(), status, reason, info);
    }
}
