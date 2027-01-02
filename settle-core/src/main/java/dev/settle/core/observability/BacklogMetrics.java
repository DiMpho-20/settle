package dev.settle.core.observability;

import dev.settle.core.db.TransactionRunner;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.util.List;
import java.util.function.ToDoubleFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private final Backlogs backlogs;
    private final TransactionRunner tx;
    private Backlog latest;
    private long readAt;

    BacklogMetrics(Backlogs backlogs, TransactionRunner tx) {
        this.backlogs = backlogs;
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
                latest = backlogs.read();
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
}
