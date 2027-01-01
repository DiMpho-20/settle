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
 * it decided about each, and the payments its own customers make to customers of Settle.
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
    private final Instant since = Instant.now();
    private final Map<String, Long> balances = new HashMap<>();
    private final Map<String, CreditTransferInstruction> pending = new LinkedHashMap<>();
    private final Map<String, PaymentStatusReport> decided = new HashMap<>();
    private final Map<String, OutgoingPayment> outgoing = new LinkedHashMap<>();
    private final List<BankStatement.Entry> booked = new ArrayList<>();

    SimulatedBank(SimulatorProperties properties, BankJournal journal) {
        this.bankCode = properties.bankCode();
        this.journal = journal;
        properties.accounts().forEach(account -> balances.put(account, 0L));
        journal.recovered().forEach(this::replay);
    }

    /** Whether the books survive a restart. */
    boolean keepsBooks() {
        return journal.isKept();
    }

    /** The time from which the books are complete. */
    Instant booksSince() {
        return since;
    }

    /** Whether the bank still has everything it booked from then on. */
    boolean remembers(Instant from) {
        return keepsBooks() || !from.isBefore(since);
    }

    synchronized long creditsFor(String endToEndId) {
        return booked.stream().filter(entry -> endToEndId.equals(entry.originalEndToEndId())
                && BankStatement.Entry.CREDIT.equals(entry.creditDebitIndicator())).count();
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

    /** Records a payment of one of its customers before it is sent. Returns false if it was recorded before. */
    synchronized boolean send(CreditTransferInstruction instruction) {
        if (!balances.containsKey(instruction.debtorAccount())) {
            throw new IllegalArgumentException("no account " + instruction.debtorAccount() + " at " + bankCode);
        }
        if (outgoing.containsKey(instruction.messageId())) {
            return false;
        }
        journal.sent(instruction);
        outgoing.put(instruction.messageId(), new OutgoingPayment(instruction, null));
        return true;
    }

    /**
     * What Settle did with a payment. The first answer counts, and only a credit takes the customer's money.
     *
     * @param report null if Settle never received the instruction
     */
    synchronized void concluded(String messageId, PaymentStatusReport report) {
        if (outgoing.get(messageId).outcome() == null) {
            var outcome = new OutgoingPayment.Outcome(messageId, report, Instant.now());
            journal.learned(outcome);
            book(outcome);
        }
    }

    synchronized Optional<OutgoingPayment> sent(String messageId) {
        return Optional.ofNullable(outgoing.get(messageId));
    }

    /** Payments whose outcome this bank does not know, for example because it crashed before the answer came. */
    synchronized List<CreditTransferInstruction> unanswered() {
        return outgoing.values().stream().filter(payment -> payment.outcome() == null).map(OutgoingPayment::instruction).toList();
    }

    /**
     * Every credit and debit booked from {@code from} up to but not including {@code to}. Empty while that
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
        balances.merge(instruction.creditorAccount(), minorUnits(instruction), Long::sum);
        booked.add(new BankStatement.Entry(bankCode + "-" + (booked.size() + 1), instruction.messageId(),
                instruction.endToEndId(), instruction.amount(), instruction.creditorAccount(), decision.creationDateTime()));
    }

    /**
     * Debits the customer if the payment was credited. That can take the account below zero: this bank does
     * not check its customers' funds, because only their payments matter here.
     */
    private void book(OutgoingPayment.Outcome outcome) {
        var payment = new OutgoingPayment(outgoing.get(outcome.messageId()).instruction(), outcome);
        outgoing.put(outcome.messageId(), payment);
        if (payment.state() == OutgoingPayment.State.CREDITED) {
            CreditTransferInstruction instruction = payment.instruction();
            balances.merge(instruction.debtorAccount(), -minorUnits(instruction), Long::sum);
            booked.add(new BankStatement.Entry(bankCode + "-" + (booked.size() + 1), instruction.messageId(), instruction.endToEndId(),
                    instruction.amount(), instruction.creditorAccount(), outcome.at(), BankStatement.Entry.DEBIT));
        }
    }

    private static long minorUnits(CreditTransferInstruction instruction) {
        return new BigDecimal(instruction.amount()).movePointRight(2).longValueExact();
    }

    private void replay(BankJournal.Line line) {
        if (line.received() != null) {
            pending.put(line.received().messageId(), line.received());
            return;
        }
        if (line.sent() != null) {
            outgoing.put(line.sent().messageId(), new OutgoingPayment(line.sent(), null));
            return;
        }
        if (line.learned() != null) {
            book(line.learned());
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
