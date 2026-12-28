package dev.settle.core.observability;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.Beneficiary;
import dev.settle.core.payments.InstructionRelay;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.payments.StatusReportHandler;
import dev.settle.core.payments.SubmitPayment;
import dev.settle.core.paymentswitch.InstructionLog;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.ClearedPayments;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.StubParticipant;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** The metrics say what happened, and nothing that was rolled back. */
@IntegrationTest
@AutoConfigureMetrics
@Import(ClearedPayments.class)
class MetricsTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @LocalServerPort int port;
    @Autowired PaymentService payments;
    @Autowired InstructionRelay relay;
    @Autowired InstructionLog instructions;
    @Autowired StatusReportHandler reports;
    @Autowired ParticipantRegistry participants;
    @Autowired LedgerFixtures fixtures;
    @Autowired ClearedPayments currencies;
    @Autowired TransactionRunner tx;
    @Autowired MeterRegistry registry;
    @Autowired BacklogMetrics backlog;
    @Autowired MutableClock clock;
    @Autowired JdbcClient jdbc;

    StubParticipant bank;
    Account alice;

    @BeforeEach
    void setUp() {
        bank = StubParticipant.start();
        participants.upsert(bank.code(), "Stub bank", bank.baseUrl());
        alice = fixtures.customer(ZAR, 100_000);
    }

    @AfterEach
    void tearDown() {
        bank.close();
        clock.reset();
    }

    @Test
    void transitionsAreCountedOnlyWhenTheyCommit() {
        Account bob = fixtures.customer(ZAR, 0);
        SubmitPayment command = new SubmitPayment(alice.id(), bob.id(), Money.of(100, ZAR), null);
        double before = transitions("RECEIVED", "COMPLETED");

        tx.run(status -> {
            payments.submit(command);
            status.setRollbackOnly();
            return null;
        });
        assertThat(transitions("RECEIVED", "COMPLETED")).isEqualTo(before);

        payments.submit(command);
        assertThat(transitions("RECEIVED", "COMPLETED")).isEqualTo(before + 1);
    }

    @Test
    void theBacklogGrowsWhileABankIsDownAndShrinksWhenItAnswers() {
        drain(); // so that only this payment moves the numbers
        double pending = gauge("settle.outbox.pending");
        double unknown = inFlight("UNKNOWN");
        bank.respondWith(503);

        Payment payment = offUs();
        Await.until(() -> bank.received().size() == 1 && inFlight("UNKNOWN") == unknown + 1);
        assertThat(gauge("settle.outbox.pending")).isEqualTo(pending + 1);
        assertThat(calls("HTTP_503")).isEqualTo(1);

        bank.respondWith(202);
        clock.advance(Duration.ofSeconds(2));
        drain();
        assertThat(inFlight("UNKNOWN")).isEqualTo(unknown);
        assertThat(gauge("settle.outbox.pending")).isLessThanOrEqualTo(pending);
        assertThat(calls("HTTP_202")).isEqualTo(1);

        long outcomes = outcomes();
        report(payment);
        report(payment);
        assertThat(outcomes()).as("decided once, although reported twice").isEqualTo(outcomes + 1);
    }

    @Test
    void aRefusedStatementCountsUntilAGoodOneArrives() {
        double before = gauge("settle.reconciliation.refused.statements");
        long cycle = jdbc.sql("""
                        INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at, status, settled_at)
                        VALUES (?, '2020-01-02', '2020-01-01', '2020-01-02', 'SETTLED', now()) RETURNING id
                        """).param(currencies.unusedCurrency().getCurrencyCode()).query(Long.class).single();
        jdbc.sql("INSERT INTO refused_statement (cycle_id, participant_code, kind, reason) VALUES (?, ?, 'TOO_LARGE', 'x')")
                .params(cycle, bank.code()).update();
        assertThat(gauge("settle.reconciliation.refused.statements")).isEqualTo(before + 1);

        jdbc.sql("""
                INSERT INTO participant_statement (statement_id, participant_code, cycle_id, entry_count, total_amount, payload)
                VALUES ('S', ?, ?, 0, 0, '{}')
                """).params(bank.code(), cycle).update();
        assertThat(gauge("settle.reconciliation.refused.statements")).isEqualTo(before);
    }

    @Test
    void prometheusCanScrapeThem() {
        offUs();
        String scraped = RestClient.create("http://localhost:" + port).get().uri("/actuator/prometheus")
                .retrieve().body(String.class);

        assertThat(scraped).contains("settle_payments_in_flight{", "settle_outbox_lag_seconds", "settle_outbox_dead_letters",
                "settle_payment_transitions_total{", "settle_db_transaction_retries_total", "settle_idempotency_replays_total",
                "settle_reconciliation_open_exceptions", "settle_reconciliation_refused_statements",
                "settle_status_reports_unreviewed_conflicts",
                "hikaricp_connections_pending");
    }

    private void drain() {
        while (relay.poll() > 0) {
            // Other tests leave events in the shared database; clear every due batch.
        }
    }

    private Payment offUs() {
        return payments.submit(SubmitPayment.offUs(alice.id(), new Beneficiary(bank.code(), "B-100", "Bob"),
                Money.of(1_000, ZAR), null));
    }

    private void report(Payment payment) {
        String messageId = instructions.forPayment(payment.id()).orElseThrow().messageId().toString();
        reports.handle(bank.code(), new PaymentStatusReport("RPT-" + UUID.randomUUID(), Instant.now(), messageId,
                payment.id().toString(), TransactionStatus.ACSC, null, null), "{}");
    }

    private double transitions(String from, String to) {
        return registry.counter("settle.payment.transitions", "from", from, "to", to).count();
    }

    private long outcomes() {
        var timer = registry.find("settle.payment.outcome").tag("outcome", "CLEARED").timer();
        return timer == null ? 0 : timer.count();
    }

    private double calls(String result) {
        return registry.get("settle.participant.call").tags("bank", bank.code(), "result", result).timer().count();
    }

    private double inFlight(String state) {
        backlog.expire();
        return registry.get("settle.payments.in.flight").tag("state", state).gauge().value();
    }

    private double gauge(String name) {
        backlog.expire();
        return registry.get(name).gauge().value();
    }
}
