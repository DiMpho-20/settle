package dev.settle.core.api;

import static dev.settle.core.api.Requests.justification;

import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.reconciliation.Reconciliation;
import dev.settle.core.reconciliation.ReconciliationException;
import dev.settle.core.reconciliation.RefusedStatement;
import dev.settle.core.reconciliation.StatementSummary;
import dev.settle.core.security.Guests;
import dev.settle.core.settlement.Settlement;
import dev.settle.core.settlement.SettlementCycle;
import dev.settle.core.settlement.SettlementCycles;
import dev.settle.core.settlement.SettlementInstructions;
import dev.settle.core.settlement.SettlementPosition;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * For operators: what was settled with whom, whether the banks' statements agree, and the
 * differences that need a person. Contract: docs/design/settlement.md.
 */
@RestController
@RequestMapping("/ops")
class SettlementController {

    static final int MAX_CYCLES = 50;
    static final int MAX_EXCEPTIONS = 100;
    static final int MAX_REFUSED = 100;

    /**
     * {@code net} is positive if the bank receives money, negative if it pays: {@code outgoing}, what Settle's
     * customers paid to it, less {@code incoming}, what its customers paid to Settle's. For Settle itself it
     * is the other way round.
     *
     * @param own whether this is Settle's own position
     */
    record Position(String bankCode, boolean own, int payments, String outgoing, int incomingPayments, String incoming, String net) {}

    /** A bank without one has not delivered a usable statement yet. */
    record Statement(String bankCode, Instant receivedAt, int lines, String total, int matched, int exceptions,
                     int openExceptions) {}

    /**
     * What the central bank has said about a cycle whose cut-off has passed.
     *
     * @param state ASKING without an answer, REFUSED, or CONFIRMED, which settles the cycle
     * @param attempts how often it was asked without getting a confirmation
     * @param problem why there is no confirmation
     * @param nextAttemptAt when it is asked again; null once it has confirmed
     */
    record CentralBankRequest(String state, int attempts, String problem, Instant askedAt, Instant nextAttemptAt, Instant confirmedAt) {

        static CentralBankRequest from(SettlementInstructions.Instruction i) {
            return i == null ? null : new CentralBankRequest(i.state().name(), i.attempts(), i.problem(), i.askedAt(),
                    i.state() == SettlementInstructions.State.CONFIRMED ? null : i.nextAttemptAt(), i.confirmedAt());
        }
    }

    /** @param centralBank null while the cycle takes payments, and if nothing cleared in it */
    record Cycle(long id, String currency, LocalDate businessDate, Instant opensAt, Instant closesAt, String status,
                 Instant settledAt, Long journalEntryId, List<Position> positions, List<Statement> statements, CentralBankRequest centralBank) {}

    /** {@code paymentAmount} is what Settle has, {@code bookedAmount} what the bank's statement says. */
    record ExceptionRow(long id, String kind, String reason, String bankCode, long cycleId, UUID paymentId, UUID incomingPaymentId,
                        String paymentState, String paymentAmount, String entryReference, String bookedAmount,
                        String currency, Instant bookedAt, Instant raisedAt, String resolvedBy, String resolution,
                        Instant resolvedAt) {

        /** Who closed a difference that a later statement explained. */
        static final String BY_ITSELF = "Settle";

        static ExceptionRow from(ReconciliationException e) {
            var resolution = e.resolution();
            return new ExceptionRow(e.id(), e.kind(), e.reason(), e.bankCode(), e.cycleId(), e.paymentId(), e.incomingPaymentId(),
                    e.paymentState(), major(e.paymentMinorUnits(), e.currency()), e.entryReference(),
                    major(e.bookedMinorUnits(), e.currency()), e.currency(), e.bookedAt(), e.raisedAt(),
                    resolution == null ? null : resolution.operator() == null ? BY_ITSELF : resolution.operator(),
                    resolution == null ? null : resolution.reason(), resolution == null ? null : resolution.resolvedAt());
        }
    }

    record ResolutionRequest(String operator, String reason) {}

    private final SettlementCycles cycles;
    private final Settlement settlement;
    private final SettlementInstructions instructions;
    private final Reconciliation reconciliation;
    private final ParticipantRegistry participants;

    SettlementController(SettlementCycles cycles, Settlement settlement, SettlementInstructions instructions, Reconciliation reconciliation,
                         ParticipantRegistry participants) {
        this.cycles = cycles;
        this.settlement = settlement;
        this.instructions = instructions;
        this.reconciliation = reconciliation;
        this.participants = participants;
    }

    /** Settlement cycles, newest first (at most 50). The first one is usually still open. */
    @GetMapping("/settlement-cycles")
    List<Cycle> cycles() {
        return withPositionsAndStatements(cycles.latest(MAX_CYCLES));
    }

    @GetMapping("/settlement-cycles/{id}")
    Cycle cycle(@PathVariable long id) {
        return cycles.find(id).map(cycle -> withPositionsAndStatements(List.of(cycle)).getFirst()).orElseThrow(() -> new NotFoundException("no settlement cycle " + id));
    }

    /** Differences between Settle and the banks, newest first (at most 100); by default only the open ones, and of every cycle. */
    @GetMapping("/reconciliation-exceptions")
    List<ExceptionRow> exceptions(@RequestParam(defaultValue = "false") boolean includeResolved,
                                  @RequestParam(required = false) Long cycleId, Principal caller) {
        return reconciliation.exceptions(cycleId, !includeResolved, MAX_EXCEPTIONS).stream().map(ExceptionRow::from)
                .map(row -> Guests.isGuest(caller) ? GuestView.of(row) : row).toList();
    }

    /** Statements Settle could not use, latest refusal first (at most 100); by default only the ones without a good one since. */
    @GetMapping("/refused-statements")
    List<RefusedStatement> refused(@RequestParam(defaultValue = "false") boolean includeResolved, Principal caller) {
        return reconciliation.refused(!includeResolved, MAX_REFUSED).stream()
                .map(statement -> Guests.isGuest(caller) ? GuestView.of(statement) : statement).toList();
    }

    /** Records how a person dealt with an exception. Moves no money. 409 if it is already resolved. */
    @PostMapping("/reconciliation-exceptions/{id}/resolution")
    ExceptionRow resolve(@PathVariable long id, @RequestBody ResolutionRequest request, Principal login) {
        return reconciliation.resolve(id, justification(login, request.operator(), request.reason())).map(ExceptionRow::from)
                .orElseThrow(() -> new NotFoundException("no reconciliation exception " + id));
    }

    /**
     * Three queries for all settled cycles together. One that has not settled takes two more, for its payments,
     * but there is only one of those for each currency, or two around a cut-off.
     */
    private List<Cycle> withPositionsAndStatements(List<SettlementCycle> found) {
        List<Long> ids = found.stream().map(SettlementCycle::id).toList();
        Map<Long, List<SettlementPosition>> positions = cycles.positions(ids);
        Map<Long, List<StatementSummary>> statements = reconciliation.statements(ids);
        Map<Long, SettlementInstructions.Instruction> requests = instructions.of(ids);
        return found.stream().map(cycle -> cycle(cycle, positions.getOrDefault(cycle.id(), List.of()), statements.getOrDefault(cycle.id(), List.of()),
                CentralBankRequest.from(requests.get(cycle.id())))).toList();
    }

    private Cycle cycle(SettlementCycle cycle, List<SettlementPosition> settled, List<StatementSummary> statements, CentralBankRequest centralBank) {
        String currency = cycle.currency().getCurrencyCode();
        return new Cycle(cycle.id(), currency, cycle.businessDate(), cycle.opensAt(), cycle.closesAt(),
                cycle.status().name(), cycle.settledAt(), cycle.journalEntryId(),
                positions(cycle, settled, currency),
                statements.stream()
                        .map(s -> new Statement(s.bankCode(), s.receivedAt(), s.lines(), major(s.totalMinorUnits(), currency),
                                s.matched(), s.exceptions(), s.openExceptions())).toList(), centralBank);
    }

    /** Final once settled. Before that, what has cleared so far, without a line for the home institution. */
    private List<Position> positions(SettlementCycle cycle, List<SettlementPosition> settled, String currency) {
        if (!cycle.settled()) {
            return settlement.positions(cycle.id()).stream().map(p -> position(p, false, currency)).toList();
        }
        return settled.stream()
                .map(p -> position(p, p.bankCode().equals(participants.ownBankCode()), currency)).toList();
    }

    private static Position position(SettlementPosition p, boolean own, String currency) {
        long outgoing = own ? p.incomingMinorUnits() - p.netMinorUnits() : p.incomingMinorUnits() + p.netMinorUnits();
        return new Position(p.bankCode(), own, p.payments(), major(outgoing, currency), p.incoming(),
                major(p.incomingMinorUnits(), currency), major(p.netMinorUnits(), currency));
    }

    private static String major(Long minorUnits, String currency) {
        return minorUnits == null ? null
                : BigDecimal.valueOf(minorUnits, Currency.getInstance(currency).getDefaultFractionDigits()).toPlainString();
    }
}
