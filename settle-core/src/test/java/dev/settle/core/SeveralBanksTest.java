package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.api.EndToEndClient;
import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.support.Await;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedBankProcess;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * Settle with its background loops and four banks that know nothing of each other: one that works, one
 * that is slow, one that turns everything away and one that is down. Each has a secret of its own.
 */
class SeveralBanksTest {

    static final Duration PATIENCE = Duration.ofSeconds(40);
    static final Map<String, String> PROFILES = new java.util.TreeMap<>(Map.of(
            "SIMA", "reliable", "SIMB", "slow", "SIMC", "rejecting", "SIMD", "unavailable"));

    static IsolatedDatabase database;
    static ConfigurableApplicationContext settle;
    static Map<String, SimulatedBankProcess> banks;
    static RestClient http;
    static EndToEndClient client;

    @BeforeAll
    static void start() throws Exception {
        database = IsolatedDatabase.create(2);
        int port = freePort();
        String url = "http://localhost:" + port;
        banks = new LinkedHashMap<>();
        List<String> settings = new java.util.ArrayList<>(List.of(
                "--server.port=" + port,
                "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name()),
                "--settle.settlement.cycle-length=1s",
                "--settle.settlement.poll-interval=100ms",
                "--settle.reconciliation.poll-interval=100ms",
                "--settle.resolution.instruction-lifetime=8s"));
        PROFILES.forEach((code, profile) -> {
            // Every bank has an account with the same number. Only the bank's code tells them apart.
            SimulatedBankProcess bank = new SimulatedBankProcess(code, List.of("B-100"), null, url)
                    .with("sim.profile", profile).with("sim.settle-token", "secret of " + code).start();
            String entry = "--settle.switch.participants[" + banks.size() + "].";
            settings.addAll(List.of(entry + "code=" + code, entry + "name=Bank", entry + "base-url=" + bank.url(),
                    entry + "token=secret of " + code));
            banks.put(code, bank);
        });
        settle = new SpringApplicationBuilder(SettleApplication.class).run(settings.toArray(String[]::new));
        http = RestClient.builder().baseUrl(url).defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        client = new EndToEndClient(http);
    }

    @AfterAll
    static void stop() {
        settle.close();
        banks.values().forEach(SimulatedBankProcess::close);
        database.close();
    }

    @AfterEach
    void theBooksAreRight() {
        assertThat(new InvariantChecker(database.jdbc()).check()).isEmpty();
    }

    @Test
    void eachPaymentTakesTheCourseOfItsOwnBank() {
        long payer = client.openAccount("100.00");
        String atA = pay(payer, "SIMA", "10.00");
        String atB = pay(payer, "SIMB", "20.00");
        String atC = pay(payer, "SIMC", "30.00");
        String atD = pay(payer, "SIMD", "15.00");

        Await.until(PATIENCE, () -> state(atA).equals("SETTLED"));
        assertThat(state(atB)).as("the slow bank is still working on it").isIn("ACCEPTED", "ROUTED");
        Await.until(PATIENCE, () -> state(atC).equals("REVERSED"));
        assertThat(client.payment(atC).get("rejectionReason")).asString().contains("MS03");
        assertThat(state(atD)).as("nobody knows yet").isIn("ACCEPTED", "UNKNOWN");
        Await.until(PATIENCE, () -> count("SELECT count(*) FROM reconciliation_item WHERE result = 'MATCHED' AND payment_id = '" + atA + "'") == 1);
        assertThat(count("SELECT count(*) FROM participant_statement WHERE participant_code = 'SIMD'"))
                .as("the statements of the others did not wait for the bank that is down").isZero();

        Await.until(PATIENCE, () -> state(atB).equals("SETTLED"));
        // The bank that was down comes back after the instruction has expired, and never received it.
        Await.until(PATIENCE, () -> count("SELECT count(*) FROM payment_instruction WHERE expires_at > now() - interval '5 seconds'"
                + " AND payment_id = '" + atD + "'") == 0);
        banks.get("SIMD").behave(Map.of());
        Await.until(PATIENCE, () -> state(atD).equals("REVERSED"));

        assertThat(banks.get("SIMA").balance("B-100")).isEqualTo(1_000);
        assertThat(banks.get("SIMB").balance("B-100")).isEqualTo(2_000);
        assertThat(banks.get("SIMC").balance("B-100")).isZero();
        assertThat(banks.get("SIMD").balance("B-100")).isZero();
        assertThat(client.balance(payer)).isEqualTo("70.00");
        assertThat(database.jdbc().sql("""
                SELECT bank_code || ' ' || sum(net_amount) FROM settlement_position GROUP BY bank_code ORDER BY bank_code
                """).query(String.class).list()).containsExactly("SETTLE -3000", "SIMA 1000", "SIMB 2000");
        Await.until(PATIENCE, () -> count("SELECT count(DISTINCT participant_code) FROM participant_statement") == 4);
        assertThat(count("SELECT count(*) FROM reconciliation_item WHERE result <> 'MATCHED'")
                - count("SELECT count(*) FROM reconciliation_resolution")).isZero();
    }

    @Test
    void aBankCannotReportForAnother() {
        assertThat(report("SIMB", "secret of SIMA")).isEqualTo(401);
        assertThat(report("SIMB", "")).isEqualTo(401);
        assertThat(report("SIMB", "secret of SIMB")).isEqualTo(200);
    }

    private static int report(String bank, String secret) {
        return http.post().uri("/participants/{code}/status-reports", bank).header("Settle-Participant-Token", secret)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("messageId", UUID.randomUUID().toString(), "originalMessageId", "none", "originalEndToEndId", "none",
                        "transactionStatus", "ACSC")).retrieve().toBodilessEntity().getStatusCode().value();
    }

    private static String pay(long payer, String bank, String amount) {
        return (String) client.payOffUs(payer, bank, "B-100", "Carol", amount).get("id");
    }

    private static String state(String payment) {
        return client.paymentState(payment);
    }

    private static long count(String sql) {
        return database.jdbc().sql(sql).query(Long.class).single();
    }

    private static int freePort() throws java.io.IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
