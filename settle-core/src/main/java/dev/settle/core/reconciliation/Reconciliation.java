package dev.settle.core.reconciliation;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.faults.FaultPoints;
import dev.settle.core.observability.PaymentContext;
import dev.settle.core.payments.OperatorAction.Justification;
import dev.settle.core.payments.RepairNotAllowedException;
import dev.settle.core.paymentswitch.Participant;
import dev.settle.core.paymentswitch.ParticipantClient;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.paymentswitch.StatementResult;
import dev.settle.core.reconciliation.ReconciliationRepository.Outstanding;
import dev.settle.core.reconciliation.RefusedStatement.Kind;
import dev.settle.core.reconciliation.StatementMatcher.Finding;
import dev.settle.core.reconciliation.StatementMatcher.Line;
import dev.settle.core.reconciliation.StatementMatcher.Result;
import dev.settle.core.reconciliation.StatementReader.InvalidStatementException;
import dev.settle.core.settlement.SettlementCycle;
import dev.settle.core.settlement.SettlementCycles;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Fetches each bank's statement for every settled cycle and compares it with Settle's payments.
 * The statement, its lines and what became of each are stored in one transaction, at most once
 * per bank and cycle. Nothing here posts to the ledger or changes a payment.
 */
@Service
public class Reconciliation {

    private static final Logger log = LoggerFactory.getLogger(Reconciliation.class);

    private final ReconciliationRepository repository;
    private final SettlementCycles cycles;
    private final ParticipantRegistry participants;
    private final ParticipantClient client;
    private final TransactionRunner tx;
    private final FaultPoints faults;
    private final PaymentContext context;

    Reconciliation(ReconciliationRepository repository, SettlementCycles cycles, ParticipantRegistry participants,
                   ParticipantClient client, TransactionRunner tx, FaultPoints faults, PaymentContext context) {
        this.repository = repository;
        this.cycles = cycles;
        this.participants = participants;
        this.client = client;
        this.tx = tx;
        this.faults = faults;
        this.context = context;
    }

    /** Asks every bank once for what it still owes. Returns how many statements were reconciled. */
    public int poll() {
        return forEachBank(this::askFor);
    }

    /**
     * Asks every bank until it has nothing more to give for now. Each bank has a thread of its own, so
     * one that does not answer keeps only its own statements waiting.
     */
    public int catchUp() {
        return forEachBank(owed -> {
            String bank = owed.getFirst().participantCode();
            int total = 0;
            for (int reconciled = askFor(owed); reconciled > 0; reconciled = askFor(outstandingFrom(bank))) {
                total += reconciled;
            }
            return total;
        });
    }

    private int forEachBank(ToIntFunction<List<Outstanding>> work) {
        Map<String, List<Outstanding>> banks = repository.outstanding().stream()
                .collect(Collectors.groupingBy(Outstanding::participantCode));
        AtomicInteger reconciled = new AtomicInteger();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            banks.forEach((bank, owed) -> threads.execute(() -> {
                try {
                    reconciled.addAndGet(work.applyAsInt(owed));
                } catch (RuntimeException e) {
                    log.error("Reconciling with {} failed; trying again at the next interval", bank, e);
                }
            }));
        }
        return reconciled.get();
    }

    private List<Outstanding> outstandingFrom(String bank) {
        return repository.outstanding().stream().filter(owed -> owed.participantCode().equals(bank)).toList();
    }

    /** See {@link ReconciliationRepository#outstanding} for what a bank is asked for. */
    private int askFor(List<Outstanding> owed) {
        int reconciled = 0;
        for (var outstanding : owed) {
            try {
                reconciled += reconcile(outstanding.cycleId(), outstanding.participantCode()) ? 1 : 0;
            } catch (RuntimeException e) {
                log.error("Reconciling cycle {} with {} failed; trying again at the next interval",
                        outstanding.cycleId(), outstanding.participantCode(), e);
            }
        }
        return reconciled;
    }

    /**
     * Fetches and reconciles one statement. Returns false, having changed nothing, if that was done
     * before or if the bank has no usable statement yet. One that it sent but that is not usable is
     * recorded for the operators.
     */
    public boolean reconcile(long cycleId, String participantCode) {
        SettlementCycle cycle = cycles.find(cycleId).filter(SettlementCycle::settled)
                .orElseThrow(() -> new IllegalArgumentException("no settled cycle " + cycleId));
        Participant participant = participants.find(participantCode)
                .orElseThrow(() -> new IllegalArgumentException("unknown participant " + participantCode));
        if (repository.hasStatement(cycleId, participantCode)) {
            return false;
        }
        StatementResult answer = client.statement(participant, cycle.currency(), cycle.opensAt(), cycle.closesAt());
        if (answer.statement() == null) {
            switch (answer.problem()) {
                case UNREADABLE -> refuse(cycleId, participantCode, Kind.UNREADABLE, answer.detail(), answer.payload());
                case LOST -> refuse(cycleId, participantCode, Kind.LOST, "it no longer has its books for this cycle", answer.payload());
                case TOO_LARGE -> refuse(cycleId, participantCode, Kind.TOO_LARGE, answer.detail(), null);
                default -> log.warn("No statement from {} for settlement cycle {}: {}", participantCode, cycleId, answer.detail());
            }
            return false;
        }
        StatementReader.Lines lines;
        try {
            lines = StatementReader.read(answer.statement(), cycle, participantCode);
        } catch (InvalidStatementException e) {
            refuse(cycleId, participantCode, Kind.INVALID, e.getMessage(), answer.payload());
            return false;
        }
        try {
            return tx.run(status -> {
                store(cycle, participantCode, answer, lines);
                return true;
            });
        } catch (DuplicateKeyException e) {
            if (repository.hasStatement(cycleId, participantCode)) {
                return false; // A concurrent run stored it first; this one rolled back whole.
            }
            String statementId = answer.statement().statementId();
            if (repository.isStatementIdUsed(statementId, participantCode)) {
                refuse(cycleId, participantCode, Kind.INVALID, "its id " + statementId + " belongs to an earlier statement",
                        answer.payload());
                return false;
            }
            throw e;
        }
    }

    private void refuse(long cycleId, String participantCode, Kind kind, String reason, String answer) {
        log.warn("Refused the statement of {} for settlement cycle {}: {}", participantCode, cycleId, reason);
        repository.recordRefusal(cycleId, participantCode, kind, reason, answer);
    }

    private void store(SettlementCycle cycle, String participantCode, StatementResult answer, StatementReader.Lines read) {
        long statement = repository.insertStatement(answer.statement().statementId(), participantCode, cycle.id(), read,
                answer.payload());
        List<Line> lines = repository.insertLines(statement, read.entries());
        List<Finding> findings = StatementMatcher.match(cycle.id(), lines,
                repository.known(cycle, participantCode, lines), repository.refusedBefore(cycle, participantCode));
        repository.insertFindings(statement, findings);
        int closed = repository.closeExplainedBy(statement);
        faults.reach(FaultPoints.Point.BEFORE_RECONCILIATION_COMMIT);

        List<Finding> exceptions = findings.stream().filter(finding -> finding.result() != Result.MATCHED).toList();
        log.info("Reconciled settlement cycle {} with {}: {} line(s), {} matched, {} exception(s), {} earlier one(s) explained",
                cycle.id(), participantCode, lines.size(), findings.size() - exceptions.size(), exceptions.size(), closed);
        exceptions.forEach(exception -> logException(participantCode, exception));
    }

    private void logException(String participantCode, Finding exception) {
        try (var ignored = exception.paymentId() == null ? null : context.about(exception.paymentId())) {
            log.warn("Reconciliation exception with {}: {} for payment {}: {}",
                    participantCode, exception.result(), exception.paymentId(), exception.reason());
        }
    }

    /** Newest first, of every cycle. */
    public List<ReconciliationException> exceptions(boolean openOnly, int limit) {
        return exceptions(null, openOnly, limit);
    }

    /** @param cycleId null for every cycle */
    public List<ReconciliationException> exceptions(Long cycleId, boolean openOnly, int limit) {
        return repository.exceptions(cycleId, openOnly, limit);
    }

    /** The statements received for a cycle; a bank that is not listed has not delivered one. */
    public List<StatementSummary> statements(long cycleId) {
        return statements(List.of(cycleId)).getOrDefault(cycleId, List.of());
    }

    /** The same for several cycles in one query. A cycle without statements is left out. */
    public Map<Long, List<StatementSummary>> statements(Collection<Long> cycleIds) {
        return repository.statements(cycleIds);
    }

    /** Statements that could not be used, latest refusal first. */
    public List<RefusedStatement> refused(boolean openOnly, int limit) {
        return repository.refused(openOnly, limit);
    }

    /**
     * Closes an exception on a person's word. It records who and why and moves no money: a
     * correction is a new payment or an agreement with the bank. Empty if there is no such exception.
     */
    public Optional<ReconciliationException> resolve(long exceptionId, Justification by) {
        return repository.exception(exceptionId).map(exception -> {
            try {
                repository.resolve(exceptionId, by);
            } catch (DuplicateKeyException e) {
                throw new RepairNotAllowedException("exception " + exceptionId + " is already resolved");
            }
            log.info("Reconciliation exception {} resolved by {}", exceptionId, by.operator());
            return repository.exception(exceptionId).orElseThrow();
        });
    }
}
