package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.api.EndToEndClient;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.simulator.ParticipantSimulatorApplication;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/**
 * Settle and the simulated participant bank as two applications talking HTTP: a payment goes in
 * through the public API, Settle routes it, the bank answers with a status report, and the
 * payment ends CLEARED or REVERSED. The invariant checker runs after each test as usual.
 */
@IntegrationTest
class EndToEndTest {

    static final String BANK = "SIME2E";
    static ConfigurableApplicationContext simulator;

    @LocalServerPort
    int port;

    @Autowired
    ParticipantRegistry participants;

    @Autowired
    JdbcClient jdbc;

    EndToEndClient settle;
    RestClient bank;

    @BeforeEach
    void startSimulator() {
        if (simulator == null) {
            simulator = new SpringApplicationBuilder(ParticipantSimulatorApplication.class)
                    .properties(Map.of(
                            // Ignore settle-core's application.yaml, which is on the same classpath.
                            "spring.config.name", "simulator-e2e",
                            "spring.autoconfigure.exclude",
                            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                                    + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
                            "server.port", "0",
                            "sim.bank-code", BANK,
                            "sim.report-delay", "50ms",
                            "sim.accounts", "E2E-1,E2E-2"))
                    .run();
        }
        int bankPort = simulator.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        bank = RestClient.create("http://localhost:" + bankPort);
        // Point each side at the other: Settle's routing table, and the bank's callback URL.
        participants.upsert(BANK, "Simulated bank (end-to-end)", "http://localhost:" + bankPort);
        bank.put().uri("/admin/settings").body(Map.of("settleUrl", "http://localhost:" + port))
                .retrieve().toBodilessEntity();
        settle = new EndToEndClient(RestClient.create("http://localhost:" + port));
    }

    @AfterAll
    static void stopSimulator() {
        if (simulator != null) {
            simulator.close();
            simulator = null;
        }
    }

    @Test
    void paymentToAnExistingAccountClearsEndToEnd() {
        long alice = settle.openAccount("100.00");

        Map<String, Object> accepted = settle.payOffUs(alice, BANK, "E2E-1", "Bob", "25.00");
        String paymentId = (String) accepted.get("id");

        assertThat(accepted.get("state")).isEqualTo("ACCEPTED");
        Await.until(Duration.ofSeconds(10), () -> "CLEARED".equals(settle.paymentState(paymentId)));
        assertThat(settle.balance(alice)).isEqualTo("75.00");
        assertThat(transitions(paymentId)).containsExactly("RECEIVED", "ACCEPTED", "ROUTED", "CLEARED");
        assertThat(bankBalance("E2E-1")).isGreaterThanOrEqualTo(2_500);
    }

    @Test
    void paymentToAnUnknownAccountIsReversedEndToEnd() {
        long alice = settle.openAccount("100.00");

        String paymentId = (String) settle.payOffUs(alice, BANK, "NO-SUCH-ACCOUNT", "Bob", "40.00").get("id");

        Await.until(Duration.ofSeconds(10), () -> "REVERSED".equals(settle.paymentState(paymentId)));
        assertThat(settle.balance(alice)).isEqualTo("100.00");
        assertThat(settle.payment(paymentId)).containsEntry("rejectionReason", "AC01");
        assertThat(transitions(paymentId)).containsExactly("RECEIVED", "ACCEPTED", "ROUTED", "REVERSED");
    }

    @Test
    void manyPaymentsAllReachAFinalState() {
        long alice = settle.openAccount("1000.00");
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String account = i % 4 == 0 ? "NOPE-" + i : "E2E-2";
            ids.add((String) settle.payOffUs(alice, BANK, account, "Bob", "1.00").get("id"));
        }

        Await.until(Duration.ofSeconds(20), () -> ids.stream().map(settle::paymentState)
                .allMatch(s -> s.equals("CLEARED") || s.equals("REVERSED")));
        assertThat(ids.stream().map(settle::paymentState).filter("REVERSED"::equals)).hasSize(5);
        assertThat(settle.balance(alice)).isEqualTo("985.00");
    }

    private java.util.List<String> transitions(String paymentId) {
        return jdbc.sql("SELECT to_state FROM payment_transition WHERE payment_id = ?::uuid ORDER BY id")
                .param(paymentId).query(String.class).list();
    }

    private long bankBalance(String account) {
        Map<?, ?> body = bank.get().uri("/accounts/{a}", account).retrieve().body(Map.class);
        return ((Number) body.get("balanceMinorUnits")).longValue();
    }
}
