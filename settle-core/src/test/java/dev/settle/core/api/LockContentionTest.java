package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.PostgresTestcontainer;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/**
 * Something holds the row that every payment to another bank needs. Those payments are turned away
 * for now, and the rest of Settle goes on. More of them arrive than the pool has connections (10).
 */
@IntegrationTest
class LockContentionTest {

    static final int BLOCKED = 30;

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    RestClient http;
    long alice;
    long bob;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        alice = ApiFixtures.openAccount(http, "100.00");
        bob = ApiFixtures.openAccount(http, null);
    }

    @Test
    void paymentsThatNeedALockedRowGet503AndTheOthersGoThrough() throws Exception {
        Map<String, Long> payers = new LinkedHashMap<>(); // a payer each, so that only the shared row is contended
        for (int i = 0; i < BLOCKED; i++) {
            payers.put(UUID.randomUUID().toString(), ApiFixtures.openAccount(http, "1.00"));
        }
        ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor();
        try (Connection holder = PostgresTestcontainer.ownerConnection()) {
            lockMoneyInTransit(holder);
            List<Future<ResponseEntity<String>>> blocked = new ArrayList<>();
            payers.forEach((key, payer) -> blocked.add(clients.submit(() -> offUs(key, payer))));
            TimeUnit.MILLISECONDS.sleep(500);

            otherPaymentsGoThrough();
            assertTurnedAway(blocked);
            holder.rollback();
        } finally {
            clients.shutdownNow();
        }

        payers.forEach((key, payer) -> {
            assertThat(offUs(key, payer).getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
            assertThat(offUs(key, payer).getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
            assertThat(jdbc.sql("SELECT count(*) FROM payment WHERE payer_account_id = ?").param(payer).query(Long.class).single())
                    .isEqualTo(1);
            assertThat(ApiFixtures.balance(http, payer)).isEqualTo("0.00");
        });
    }

    /** The banks' answers need the same row, and must not use up the connections either. */
    @Test
    void reportsThatNeedALockedRowGet503AndAreAppliedWhenTheyComeAgain() throws Exception {
        Map<String, String> reports = new LinkedHashMap<>(); // report by payment id
        for (int i = 0; i < BLOCKED; i++) {
            offUs(UUID.randomUUID().toString(), alice);
        }
        String sent = "SELECT count(*) FROM payment_instruction i JOIN payment p ON p.id = i.payment_id WHERE p.payer_account_id = ?";
        Await.until(() -> jdbc.sql(sent).param(alice).query(Long.class).single() == BLOCKED);
        jdbc.sql(sent.replace("count(*)", "p.id::text AS payment, i.message_id::text AS message")).param(alice).query().listOfRows()
                .forEach(row -> reports.put((String) row.get("payment"), """
                        {"messageId": "RPT-%s", "originalMessageId": "%s", "originalEndToEndId": "%s", "transactionStatus": "RJCT", "statusReason": "AC04"}
                        """.formatted(UUID.randomUUID(), row.get("message"), row.get("payment"))));

        ExecutorService banks = Executors.newVirtualThreadPerTaskExecutor();
        try (Connection holder = PostgresTestcontainer.ownerConnection()) {
            lockMoneyInTransit(holder);
            List<Future<ResponseEntity<String>>> blocked = new ArrayList<>();
            reports.values().forEach(report -> blocked.add(banks.submit(() -> report(report))));
            TimeUnit.MILLISECONDS.sleep(500);
            otherPaymentsGoThrough();
            assertTurnedAway(blocked);
            holder.rollback();
        } finally {
            banks.shutdownNow();
        }

        reports.values().forEach(report -> assertThat(report(report).getBody()).contains("\"APPLIED\""));
        assertThat(ApiFixtures.balance(http, alice)).isEqualTo("95.00"); // all refunded once; five on-us payments
    }

    private static void lockMoneyInTransit(Connection holder) throws SQLException {
        holder.createStatement().execute("""
                SELECT 1 FROM account_balance WHERE account_id = (SELECT id FROM account WHERE code = 'IN-TRANSIT-ZAR') FOR UPDATE
                """);
    }

    private void otherPaymentsGoThrough() {
        for (int i = 0; i < 5; i++) {
            long started = System.nanoTime();
            assertThat(ApiFixtures.pay(http, UUID.randomUUID().toString(), IdempotencyApiTest.body(alice, bob, "1.00"))
                    .getStatusCode().value()).isEqualTo(201);
            assertThat((System.nanoTime() - started) / 1_000_000).as("milliseconds").isLessThan(1_000);
        }
        assertThat(http.get().uri("/actuator/health").retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(200);
    }

    private static void assertTurnedAway(List<Future<ResponseEntity<String>>> blocked) throws Exception {
        for (Future<ResponseEntity<String>> answer : blocked) {
            ResponseEntity<String> response = answer.get(15, TimeUnit.SECONDS);
            assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(503);
            assertThat(response.getHeaders().getFirst("Retry-After")).matches("[1-9]\\d?");
            assertThat(response.getBody()).contains("temporarily-unavailable").doesNotContain("ERROR", "lock timeout", "Hikari");
        }
    }

    private ResponseEntity<String> report(String report) {
        return http.post().uri("/participants/SIMA/status-reports").contentType(MediaType.APPLICATION_JSON).body(report)
                .retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> offUs(String key, long payer) {
        return ApiFixtures.pay(http, key, IdempotencyApiTest.offUsBody(payer, "SIMA", "B-100", "1.00"));
    }
}
