package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.api.EndToEndClient;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.SimulatedBankProcess;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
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
    static SimulatedBankProcess bank;

    @LocalServerPort
    int port;

    @Autowired
    ParticipantRegistry participants;

    @Autowired
    JdbcClient jdbc;

    EndToEndClient settle;

    @BeforeEach
    void startBank() {
        if (bank == null) {
            bank = new SimulatedBankProcess(BANK, List.of("E2E-1", "E2E-2"), null, "http://localhost:" + port).start();
        }
        participants.upsert(BANK, "Simulated bank (end-to-end)", bank.url());
        settle = new EndToEndClient(RestClient.create("http://localhost:" + port));
    }

    @AfterAll
    static void stopBank() {
        bank.close();
        bank = null;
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
        assertThat(bank.balance("E2E-1")).isGreaterThanOrEqualTo(2_500);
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
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String account = i % 4 == 0 ? "NOPE-" + i : "E2E-2";
            ids.add((String) settle.payOffUs(alice, BANK, account, "Bob", "1.00").get("id"));
        }

        Await.until(Duration.ofSeconds(20), () -> ids.stream().map(settle::paymentState)
                .allMatch(s -> s.equals("CLEARED") || s.equals("REVERSED")));
        assertThat(ids.stream().map(settle::paymentState).filter("REVERSED"::equals)).hasSize(5);
        assertThat(settle.balance(alice)).isEqualTo("985.00");
    }

    private List<String> transitions(String paymentId) {
        return jdbc.sql("SELECT to_state FROM payment_transition WHERE payment_id = ?::uuid ORDER BY id")
                .param(paymentId).query(String.class).list();
    }
}
