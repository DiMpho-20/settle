package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.api.EndToEndClient;
import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.StubParticipant;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.client.RestClient;

/**
 * T-02. Settle with its background jobs running, against a bank whose answers stop halfway. The
 * time limit for a call is far longer than the test, so what is tested is that the jobs do not
 * wait for each other, not that the call ends in time.
 */
class StalledBankTest {

    static final Duration PATIENCE = Duration.ofSeconds(10);

    @Test
    void cyclesSettleWhileEveryCallToTheBankIsStuck() {
        try (IsolatedDatabase database = IsolatedDatabase.create(2);
             StubParticipant bank = StubParticipant.start().stall(StubParticipant.Stall.SILENT);
             ConfigurableApplicationContext settle = start(database)) {
            settle.getBean(ParticipantRegistry.class).upsert(bank.code(), "Stalled bank", bank.baseUrl());
            var client = new EndToEndClient(RestClient.create(
                    "http://localhost:" + settle.getEnvironment().getProperty("local.server.port")));
            long payer = client.openAccount("1000.00");

            List<String> payments = Stream.of("10.00", "20.00", "30.00")
                    .map(amount -> (String) client.payOffUs(payer, bank.code(), "B-1", "Bob", amount).get("id")).toList();
            Await.until(PATIENCE, () -> bank.received().size() == 3
                    && bank.enquiries().size() + bank.statementRequests().size() > 0);

            // From here on a job waits for the bank. Only cycles that settle from now on count.
            long before = settledCycles(database);
            Await.until(PATIENCE, () -> settledCycles(database) >= before + 2);
            // Nor do the two jobs that call the bank wait for each other.
            Await.until(PATIENCE, () -> !bank.enquiries().isEmpty() && !bank.statementRequests().isEmpty());

            assertThat(payments).allSatisfy(payment -> assertThat(client.paymentState(payment)).isIn("ACCEPTED", "UNKNOWN"));
            assertThat(database.jdbc().sql("SELECT count(*) FROM reversal").query(Long.class).single()).isZero();
            assertThat(new InvariantChecker(database.jdbc()).check()).isEmpty();
            bank.stall(StubParticipant.Stall.NONE); // lets Settle stop without waiting for its calls
        }
    }

    private static ConfigurableApplicationContext start(IsolatedDatabase database) {
        return new SpringApplicationBuilder(SettleApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name()),
                "--settle.switch.request-timeout=60s",
                "--settle.outbox.claim-lease=61s",
                "--settle.resolution.clock-skew-margin=60s",
                "--settle.resolution.report-deadline=200ms",
                "--settle.resolution.sweep-interval=100ms",
                "--settle.settlement.cycle-length=1s",
                "--settle.settlement.poll-interval=100ms",
                "--settle.reconciliation.poll-interval=100ms");
    }

    private static long settledCycles(IsolatedDatabase database) {
        return database.jdbc().sql("SELECT count(*) FROM settlement_cycle WHERE status = 'SETTLED'").query(Long.class).single();
    }
}
