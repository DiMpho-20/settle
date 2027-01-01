package dev.settle.core.console;

import dev.settle.core.payments.PaymentState;
import dev.settle.core.payments.ResolutionProperties;
import dev.settle.core.payments.UnresolvedPayment;
import dev.settle.core.payments.UnresolvedPayments;
import dev.settle.core.reconciliation.Reconciliation;
import dev.settle.core.reconciliation.RefusedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Reads what the operator console shows. */
@Component
public class OperatorConsole {

    static final int MAX_OPEN = 100;
    static final int MAX_FINISHED = 20;

    private final JdbcClient jdbc;
    private final UnresolvedPayments unresolved;
    private final Reconciliation reconciliation;
    private final LedgerEntries ledgerEntries;
    private final ResolutionProperties resolution;
    private final Clock clock;

    OperatorConsole(JdbcClient jdbc, UnresolvedPayments unresolved, Reconciliation reconciliation,
                    LedgerEntries ledgerEntries, ResolutionProperties resolution, Clock clock) {
        this.jdbc = jdbc;
        this.unresolved = unresolved;
        this.reconciliation = reconciliation;
        this.ledgerEntries = ledgerEntries;
        this.resolution = resolution;
        this.clock = clock;
    }

    /** Unreviewed conflicts first, then payments in flight, oldest first. */
    public Desk desk() {
        Instant now = clock.instant();
        List<Desk.Item> open = new ArrayList<>(conflicts());
        open.addAll(inFlight(now));
        return new Desk(now, inTransit(), open, reconciliation.refused(true, MAX_OPEN).stream()
                .filter(refused -> refused.kind() != RefusedStatement.Kind.LOST).toList(), finished());
    }

    /** Everything recorded about a payment, in order. Empty if there is no such payment. */
    public Optional<History> history(UUID paymentId) {
        return summary(paymentId).map(payment -> new History(payment, events(paymentId),
                ledgerEntries.ofPayment(paymentId), settlementCycleOf(paymentId).orElse(null)));
    }

    /**
     * @param entries the ledger entries that moved its money, oldest first
     * @param settlementCycleId the cycle that pays the other bank for it; null until it has cleared
     */
    public record History(PaymentSummary payment, List<PaymentEvent> events, List<LedgerEntry> entries,
                          Long settlementCycleId) {}

    /** A journal entry with its accounts. Empty if there is no such entry. */
    public Optional<LedgerEntry> ledgerEntry(long id) {
        return ledgerEntries.find(id);
    }

    private Optional<Long> settlementCycleOf(UUID paymentId) {
        return jdbc.sql("SELECT settlement_cycle_id FROM payment WHERE id = ? AND settlement_cycle_id IS NOT NULL")
                .param(paymentId).query(Long.class).optional();
    }

    private List<Desk.Item> inFlight(Instant now) {
        List<UnresolvedPayment> open = unresolved.olderThan(Duration.ZERO, MAX_OPEN);
        Map<UUID, Listed> listed = new HashMap<>();
        jdbc.sql("""
                        SELECT s.*, e.id AS dead_letter FROM (%s) s
                          LEFT JOIN outbox_event e ON e.payment_id = s.id AND e.status = 'DEAD'
                         WHERE s.id = ANY(:ids)
                        """.formatted(PaymentSummary.SELECT))
                .param("ids", open.stream().map(o -> o.payment().id()).toArray(UUID[]::new))
                .query((rs, row) -> new Listed(PaymentSummary.MAPPER.mapRow(rs, row), rs.getObject("dead_letter", Long.class)))
                .list().forEach(l -> listed.put(l.payment().id(), l));
        return open.stream().map(o -> inFlight(o, listed.get(o.payment().id()), now)).toList();
    }

    private record Listed(PaymentSummary payment, Long deadLetter) {}

    private Desk.Item inFlight(UnresolvedPayment open, Listed listed, Instant now) {
        boolean unknown = open.payment().state() == PaymentState.UNKNOWN;
        Instant resolvableFrom = unknown && open.expiresAt() != null ? open.expiresAt().plus(resolution.clockSkewMargin()) : null;
        boolean canResolve = unknown && (resolvableFrom == null || !now.isBefore(resolvableFrom));
        boolean canStillArrive = open.expiresAt() == null || now.isBefore(open.expiresAt());
        // Given up before an instruction was written: no bank has heard of it, so it may be refunded at once.
        boolean neverSent = open.payment().state() == PaymentState.ACCEPTED && open.expiresAt() == null && listed.deadLetter() != null;
        return new Desk.Item(listed.payment(), open.explanation(), open.nextCheckAt(), canResolve, resolvableFrom,
                canStillArrive ? listed.deadLetter() : null, neverSent, null);
    }

    private List<Desk.Item> conflicts() {
        return jdbc.sql("""
                        SELECT s.*, m.id AS report_id, m.conflict_kind, m.message_id, m.participant_code, m.reported_status, m.detail, m.received_at
                          FROM inbound_message m
                          JOIN (%s) s ON s.id = m.payment_id
                         WHERE m.outcome = 'CONFLICT'
                           AND NOT EXISTS (SELECT 1 FROM operator_action o WHERE o.inbound_message_id = m.id)
                         ORDER BY m.received_at
                         LIMIT ?
                        """.formatted(PaymentSummary.SELECT))
                .param(MAX_OPEN)
                .query((rs, row) -> new Desk.Item(PaymentSummary.MAPPER.mapRow(rs, row), rs.getString("detail"), null,
                        false, null, null, false, new Desk.Conflict(rs.getLong("report_id"),
                                rs.getString("conflict_kind"), rs.getString("message_id"), rs.getString("participant_code"),
                                rs.getString("reported_status"), rs.getTimestamp("received_at").toInstant())))
                .list();
    }

    private List<Desk.Amount> inTransit() {
        return jdbc.sql("""
                        SELECT currency, sum(amount)::bigint AS total FROM payment
                         WHERE next_check_at IS NOT NULL GROUP BY currency ORDER BY currency
                        """)
                .query((rs, row) -> new Desk.Amount(
                        PaymentSummary.major(rs.getLong("total"), rs.getString("currency")), rs.getString("currency")))
                .list();
    }

    private List<PaymentSummary> finished() {
        return jdbc.sql(PaymentSummary.SELECT + " WHERE p.next_check_at IS NULL ORDER BY p.updated_at DESC, p.id LIMIT ?")
                .param(MAX_FINISHED).query(PaymentSummary.MAPPER).list();
    }

    private Optional<PaymentSummary> summary(UUID paymentId) {
        return jdbc.sql(PaymentSummary.SELECT + " WHERE p.id = ?")
                .param(paymentId).query(PaymentSummary.MAPPER).optional();
    }

    private List<PaymentEvent> events(UUID paymentId) {
        // A delivery is recorded when it ends, an enquiry with the time it was asked.
        return jdbc.sql("""
                        SELECT CASE a.kind WHEN 'ENQUIRY' THEN a.attempted_at
                                    ELSE a.attempted_at - a.duration_ms * interval '1 millisecond' END AS at,
                               CASE a.kind WHEN 'ENQUIRY' THEN 'ENQUIRY' ELSE 'DELIVERY' END AS kind,
                               a.outcome AS what, a.duration_ms::bigint AS duration_ms, NULL AS outcome,
                               a.detail, NULL AS operator, lpad(a.id::text, 20, '0') AS seq
                          FROM payment_attempt a JOIN payment_instruction i ON i.message_id = a.message_id
                         WHERE i.payment_id = :id
                        UNION ALL
                        SELECT received_at, 'REPORT', coalesce(reported_status, message_type), NULL, outcome, detail, NULL, message_id
                          FROM inbound_message WHERE payment_id = :id
                        UNION ALL
                        SELECT occurred_at, 'STATE', to_state, NULL, NULL, cause, NULL, lpad(id::text, 20, '0')
                          FROM payment_transition WHERE payment_id = :id
                        UNION ALL
                        SELECT performed_at, 'OPERATOR', action, NULL, NULL, reason, operator, lpad(id::text, 20, '0')
                          FROM operator_action WHERE payment_id = :id
                         ORDER BY at, seq
                        """)
                .param("id", paymentId)
                .query((rs, row) -> new PaymentEvent(rs.getTimestamp("at").toInstant(),
                        PaymentEvent.Kind.valueOf(rs.getString("kind")), rs.getString("what"),
                        rs.getObject("duration_ms", Long.class), rs.getString("outcome"), rs.getString("detail"),
                        rs.getString("operator")))
                .list().stream() // not .stream(), which holds a connection until it is closed
                .sorted(Comparator.comparing(PaymentEvent::at).thenComparing(PaymentEvent::kind)) // stable
                .toList();
    }
}
