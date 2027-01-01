package dev.settle.core.observability;

import dev.settle.core.db.TransactionRunner;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Gauges for work that is waiting: on another bank, on the outbox relay, or on a person. They are
 * read from the database, so they are right after a restart and the same on every instance. One
 * reading serves all gauges for a few seconds, however often they are scraped.
 */
@Component
class BacklogMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(BacklogMetrics.class);
    private static final Duration MAX_AGE = Duration.ofSeconds(5);
    private static final List<String> IN_FLIGHT = List.of("ACCEPTED", "ROUTED", "UNKNOWN");

    private record Backlog(Map<String, Long> inFlight, double oldestInFlightSeconds, long outboxPending,
                           double outboxLagSeconds, long deadLetters, long unreviewedConflicts, long openExceptions,
                           long refusedStatements, long unconfirmedCycles) {}

    private final JdbcClient jdbc;
    private final TransactionRunner tx;
    private Backlog latest;
    private long readAt;

    BacklogMetrics(JdbcClient jdbc, TransactionRunner tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        for (String state : IN_FLIGHT) {
            Gauge.builder("settle.payments.in.flight", this, metrics -> metrics.read(b -> b.inFlight().getOrDefault(state, 0L)))
                    .description("Payments waiting on another bank").tag("state", state).register(registry);
        }
        gauge(registry, "settle.payments.in.flight.oldest", "seconds", "Age of the oldest payment waiting on another bank",
                Backlog::oldestInFlightSeconds);
        gauge(registry, "settle.outbox.pending", null, "Instructions not yet acknowledged by their bank", Backlog::outboxPending);
        gauge(registry, "settle.outbox.lag", "seconds", "How long the oldest unacknowledged instruction has waited",
                Backlog::outboxLagSeconds);
        gauge(registry, "settle.outbox.dead.letters", null, "Instructions given up on, for payments still in flight",
                Backlog::deadLetters);
        gauge(registry, "settle.status.reports.unreviewed.conflicts", null, "Contradictory reports nobody has reviewed",
                Backlog::unreviewedConflicts);
        gauge(registry, "settle.reconciliation.open.exceptions", null, "Reconciliation exceptions nobody has resolved",
                Backlog::openExceptions);
        gauge(registry, "settle.reconciliation.refused.statements", null, "Statements that could not be used, with no good one since",
                Backlog::refusedStatements);
        gauge(registry, "settle.settlement.unconfirmed.cycles", null, "Closed cycles that the central bank has not confirmed",
                Backlog::unconfirmedCycles);
        FunctionCounter.builder("settle.db.transaction.retries", tx, TransactionRunner::retryCount)
                .description("Transactions run again after a deadlock or serialization failure").register(registry);
    }

    private void gauge(MeterRegistry registry, String name, String unit, String description, ToDoubleFunction<Backlog> value) {
        Gauge.builder(name, this, metrics -> metrics.read(value)).baseUnit(unit).description(description).register(registry);
    }

    /** NaN, which Prometheus shows as a gap, when the database cannot answer. */
    private synchronized double read(ToDoubleFunction<Backlog> value) {
        if (readAt == 0 || System.nanoTime() - readAt > MAX_AGE.toNanos()) {
            try {
                latest = query();
            } catch (RuntimeException e) {
                log.warn("Could not read the backlog for metrics: {}", e.getMessage());
                latest = null;
            }
            readAt = System.nanoTime();
        }
        return latest == null ? Double.NaN : value.applyAsDouble(latest);
    }

    /** Makes the next reading fresh. For tests. */
    synchronized void expire() {
        readAt = 0;
    }

    private Backlog query() {
        // next_check_at is set exactly while a payment waits on another bank, and is indexed.
        Map<String, Long> inFlight = jdbc.sql("""
                        SELECT state, count(*) AS payments FROM payment WHERE next_check_at IS NOT NULL GROUP BY state
                        """)
                .query((rs, row) -> Map.entry(rs.getString("state"), rs.getLong("payments"))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        return jdbc.sql("""
                        SELECT (SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)
                                  FROM payment WHERE next_check_at IS NOT NULL) AS oldest,
                               (SELECT count(*) FROM outbox_event WHERE status = 'PENDING') AS pending,
                               (SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)
                                  FROM outbox_event WHERE status = 'PENDING') AS lag,
                               (SELECT count(*) FROM outbox_event e JOIN payment p ON p.id = e.payment_id
                                 WHERE e.status = 'DEAD' AND p.next_check_at IS NOT NULL) AS dead,
                               (SELECT count(*) FROM inbound_message m WHERE m.outcome = 'CONFLICT'
                                   AND NOT EXISTS (SELECT 1 FROM operator_action a WHERE a.inbound_message_id = m.id)) AS conflicts,
                               (SELECT count(*) FROM reconciliation_item i WHERE i.result <> 'MATCHED'
                                   AND NOT EXISTS (SELECT 1 FROM reconciliation_resolution r WHERE r.item_id = i.id)) AS exceptions,
                               (SELECT count(*) FROM refused_statement r
                                 WHERE NOT EXISTS (SELECT 1 FROM participant_statement s
                                                    WHERE s.cycle_id = r.cycle_id AND s.participant_code = r.participant_code)) AS refused,
                               (SELECT count(*) FROM settlement_cycle c WHERE c.status = 'OPEN' AND c.closed_at IS NOT NULL) AS unconfirmed
                        """)
                .query((rs, row) -> new Backlog(inFlight, Math.max(0, rs.getDouble("oldest")), rs.getLong("pending"),
                        Math.max(0, rs.getDouble("lag")), rs.getLong("dead"), rs.getLong("conflicts"), rs.getLong("exceptions"),
                        rs.getLong("refused"), rs.getLong("unconfirmed")))
                .single();
    }
}
