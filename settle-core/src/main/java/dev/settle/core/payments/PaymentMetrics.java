package dev.settle.core.payments;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Counts what happened to payments, once the transaction that did it has committed. */
@Component
class PaymentMetrics {

    private final MeterRegistry registry;
    private final Clock clock;

    PaymentMetrics(MeterRegistry registry, Clock clock) {
        this.registry = registry;
        this.clock = clock;
    }

    void moved(PaymentState from, PaymentState to) {
        afterCommit(() -> registry.counter("settle.payment.transitions",
                "from", from == null ? "NONE" : from.name(), "to", to.name()).increment());
    }

    /** An off-us payment got its outcome: how long did the customer wait for it? */
    void decided(Payment payment, PaymentState outcome) {
        afterCommit(() -> Timer.builder("settle.payment.outcome")
                .description("Time from submitting an off-us payment to CLEARED or REVERSED")
                .tag("outcome", outcome.name())
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(5))
                .maximumExpectedValue(Duration.ofMinutes(5))
                .register(registry)
                .record(Duration.between(payment.createdAt(), clock.instant())));
    }

    void reported(StatusReportHandler.Result result) {
        registry.counter("settle.status.reports", "result", result.name()).increment();
    }

    private static void afterCommit(Runnable count) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            count.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                count.run();
            }
        });
    }
}
