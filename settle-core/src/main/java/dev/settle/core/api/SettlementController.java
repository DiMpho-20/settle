package dev.settle.core.api;

import static dev.settle.core.api.Requests.justification;

import dev.settle.core.payments.PaymentsInCycle;
import dev.settle.core.reconciliation.Reconciliation;
import dev.settle.core.reconciliation.ReconciliationException;
import dev.settle.core.reconciliation.RefusedStatement;
import dev.settle.core.security.Guests;
import dev.settle.core.settlement.SettlementCycle;
import dev.settle.core.settlement.SettlementCycles;
import java.security.Principal;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Currency;
import java.util.List;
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

    /** {@code net} is positive if the bank receives money, negative if it pays. */
    record Position(String bankCode, int payments, String net) {}

    /** A bank without one has not delivered a usable statement yet. */
    record Statement(String bankCode, Instant receivedAt, int lines, String total, int matched, int exceptions,
                     int openExceptions) {}

    record Cycle(long id, String currency, LocalDate businessDate, Instant opensAt, Instant closesAt, String status,
                 Instant settledAt, Long journalEntryId, List<Position> positions, List<Statement> statements) {}

    /** {@code paymentAmount} is what Settle has, {@code bookedAmount} what the bank's statement says. */
    record ExceptionRow(long id, String kind, String reason, String bankCode, long cycleId, UUID paymentId,
                        String paymentState, String paymentAmount, String entryReference, String bookedAmount,
                        String currency, Instant bookedAt, Instant raisedAt, String resolvedBy, String resolution,
                        Instant resolvedAt) {

        /** Who closed a difference that a later statement explained. */
        static final String BY_ITSELF = "Settle";

        static ExceptionRow from(ReconciliationException e) {
            var resolution = e.resolution();
            return new ExceptionRow(e.id(), e.kind(), e.reason(), e.bankCode(), e.cycleId(), e.paymentId(),
                    e.paymentState(), major(e.paymentMinorUnits(), e.currency()), e.entryReference(),
                    major(e.bookedMinorUnits(), e.currency()), e.currency(), e.bookedAt(), e.raisedAt(),
                    resolution == null ? null : resolution.operator() == null ? BY_ITSELF : resolution.operator(),
                    resolution == null ? null : resolution.reason(), resolution == null ? null : resolution.resolvedAt());
        }
    }

    record ResolutionRequest(String operator, String reason) {}

    private final SettlementCycles cycles;
    private final PaymentsInCycle payments;
    private final Reconciliation reconciliation;

    SettlementController(SettlementCycles cycles, PaymentsInCycle payments, Reconciliation reconciliation) {
        this.cycles = cycles;
        this.payments = payments;
        this.reconciliation = reconciliation;
    }

    /** Settlement cycles, newest first (at most 50). The first one is usually still open. */
    @GetMapping("/settlement-cycles")
    List<Cycle> cycles() {
        return cycles.latest(MAX_CYCLES).stream().map(this::cycle).toList();
    }

    @GetMapping("/settlement-cycles/{id}")
    Cycle cycle(@PathVariable long id) {
        return cycles.find(id).map(this::cycle).orElseThrow(() -> new NotFoundException("no settlement cycle " + id));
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

    private Cycle cycle(SettlementCycle cycle) {
        String currency = cycle.currency().getCurrencyCode();
        return new Cycle(cycle.id(), currency, cycle.businessDate(), cycle.opensAt(), cycle.closesAt(),
                cycle.status().name(), cycle.settledAt(), cycle.journalEntryId(),
                positions(cycle, currency),
                reconciliation.statements(cycle.id()).stream()
                        .map(s -> new Statement(s.bankCode(), s.receivedAt(), s.lines(), major(s.totalMinorUnits(), currency),
                                s.matched(), s.exceptions(), s.openExceptions())).toList());
    }

    /** Final once settled. Before that, what has cleared so far, without a line for the home institution. */
    private List<Position> positions(SettlementCycle cycle, String currency) {
        if (!cycle.settled()) {
            return payments.owed(cycle.id()).stream()
                    .map(o -> new Position(o.bankCode(), o.payments(), major(o.minorUnits(), currency))).toList();
        }
        return cycles.positions(cycle.id()).stream()
                .map(p -> new Position(p.bankCode(), p.payments(), major(p.netMinorUnits(), currency))).toList();
    }

    private static String major(Long minorUnits, String currency) {
        return minorUnits == null ? null
                : BigDecimal.valueOf(minorUnits, Currency.getInstance(currency).getDefaultFractionDigits()).toPlainString();
    }
}
