package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.StubParticipant;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/**
 * Something holds a row that many payments need: the one of money in transit, or a customer's. Those
 * payments are turned away for now, and the rest of Settle goes on. More of them arrive than the
 * pool has connections (10).
 */
@IntegrationTest
class LockContentionTest {

    static final int BLOCKED = 30;

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ParticipantRegistry participants;

    StubParticipant bank;
    RestClient http;
    long alice;
    long bob;

    @BeforeEach
    void setUp() {
        bank = StubParticipant.start();
        participants.upsert(bank.code(), "Stub bank", bank.baseUrl());
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        alice = ApiFixtures.openAccount(http, "100.00");
        bob = ApiFixtures.openAccount(http, null);
    }

    @AfterEach
    void tearDown() {
        bank.close();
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
        payers.values().forEach(payer -> ApiFixtures.rejectAll(http, jdbc, bank.code(), payer, 1));
    }

    /** The banks' answers need the same row, and must not use up the connections either. */
    @Test
    void reportsThatNeedALockedRowGet503AndAreAppliedWhenTheyComeAgain() throws Exception {
        for (int i = 0; i < BLOCKED; i++) {
            offUs(UUID.randomUUID().toString(), alice);
        }
        List<String> reports = ApiFixtures.rejections(jdbc, alice, BLOCKED);

        ExecutorService banks = Executors.newVirtualThreadPerTaskExecutor();
        try (Connection holder = PostgresTestcontainer.ownerConnection()) {
            lockMoneyInTransit(holder);
            List<Future<ResponseEntity<String>>> blocked = new ArrayList<>();
            reports.forEach(report -> blocked.add(banks.submit(() -> ApiFixtures.report(http, bank.code(), report))));
            TimeUnit.MILLISECONDS.sleep(500);
            otherPaymentsGoThrough();
            assertTurnedAway(blocked);
            holder.rollback();
        } finally {
            banks.shutdownNow();
        }

        reports.forEach(report -> assertThat(ApiFixtures.report(http, bank.code(), report).getBody()).contains("\"APPLIED\""));
        assertThat(ApiFixtures.balance(http, alice)).isEqualTo("95.00"); // all refunded once; five on-us payments
    }

    /** The same for a customer's own row, which payments from and to that customer need. */
    @Test
    void aLockedCustomerAccountHoldsUpOnlyItsOwnPayments() throws Exception {
        long locked = ApiFixtures.openAccount(http, "100.00");
        ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor();
        try (Connection holder = PostgresTestcontainer.ownerConnection()) {
            holder.createStatement().execute("SELECT 1 FROM account_balance WHERE account_id = " + locked + " FOR UPDATE");
            List<Future<ResponseEntity<String>>> blocked = new ArrayList<>();
            for (int i = 0; i < BLOCKED; i++) {
                blocked.add(clients.submit(() -> ApiFixtures.pay(http, UUID.randomUUID().toString(),
                        IdempotencyApiTest.body(locked, ApiFixtures.openAccount(http, null), "1.00"))));
            }
            TimeUnit.MILLISECONDS.sleep(500);
            otherPaymentsGoThrough();
            assertTurnedAway(blocked);
            holder.rollback();
        } finally {
            clients.shutdownNow();
        }
        assertThat(ApiFixtures.balance(http, locked)).isEqualTo("100.00");
    }

    /** A payment locks its rows one after the other. While it waits for one, it keeps those it already has. */
    @Test
    void aPaymentThatWaitsForItsPayerHoldsUpNoOtherPaymentToABank() throws Exception {
        offUs(UUID.randomUUID().toString(), alice); // from now on the in-transit account exists, with a lower id than the next payer
        long locked = ApiFixtures.openAccount(http, "100.00");
        List<Long> milliseconds = new ArrayList<>();
        ExecutorService client = Executors.newVirtualThreadPerTaskExecutor();
        try (Connection holder = PostgresTestcontainer.ownerConnection()) {
            holder.createStatement().execute("SELECT 1 FROM account_balance WHERE account_id = " + locked + " FOR UPDATE");
            Future<ResponseEntity<String>> blocked = client.submit(() -> offUs(UUID.randomUUID().toString(), locked));
            TimeUnit.MILLISECONDS.sleep(500);
            for (int i = 0; i < 2; i++) {
                long started = System.nanoTime();
                assertThat(offUs(UUID.randomUUID().toString(), alice).getStatusCode().value()).isEqualTo(202);
                milliseconds.add((System.nanoTime() - started) / 1_000_000);
            }
            assertTurnedAway(List.of(blocked));
            holder.rollback();
        } finally {
            client.shutdownNow();
            ApiFixtures.rejectAll(http, jdbc, bank.code(), alice, 3);
        }
        assertThat(milliseconds).allSatisfy(taken -> assertThat(taken).isLessThan(1_000));
    }

    /** A refund needs its customer's row as well. Banks reject many payments at once when they come back after an outage. */
    @Test
    void refundsToALockedCustomerLeaveRoomForOtherPaymentsToBanks() throws Exception {
        for (int i = 0; i < BLOCKED; i++) {
            offUs(UUID.randomUUID().toString(), alice);
        }
        List<String> reports = ApiFixtures.rejections(jdbc, alice, BLOCKED);
        long other = ApiFixtures.openAccount(http, "100.00");
        ExecutorService banks = Executors.newVirtualThreadPerTaskExecutor();
        try (Connection holder = PostgresTestcontainer.ownerConnection()) {
            lockCustomers(holder, alice);
            List<Future<ResponseEntity<String>>> blocked = new ArrayList<>();
            reports.forEach(report -> blocked.add(banks.submit(() -> ApiFixtures.report(http, bank.code(), report))));
            TimeUnit.MILLISECONDS.sleep(300);
            paymentsToBanksGoThrough(other, 1_000);
            assertTurnedAway(blocked);
            holder.rollback();
        } finally {
            banks.shutdownNow();
        }
        assertThat(ApiFixtures.balance(http, alice)).as("nothing was refunded halfway").isEqualTo("70.00");

        reports.forEach(report -> assertThat(ApiFixtures.report(http, bank.code(), report).getBody()).contains("\"APPLIED\""));
        reports.forEach(report -> assertThat(ApiFixtures.report(http, bank.code(), report).getBody()).contains("\"DUPLICATE\""));
        assertThat(ApiFixtures.balance(http, alice)).as("each refunded once").isEqualTo("100.00");
        ApiFixtures.rejectAll(http, jdbc, bank.code(), other, 5);
    }

    /** Three for each of two customers would fill all six places. None may keep one for long. */
    @Test
    void twoLockedCustomersTogetherLeaveRoomForOtherPaymentsToBanks() throws Exception {
        long first = ApiFixtures.openAccount(http, "100.00");
        long second = ApiFixtures.openAccount(http, "100.00");
        ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor();
        try (Connection holder = PostgresTestcontainer.ownerConnection()) {
            lockCustomers(holder, first, second);
            List<Future<ResponseEntity<String>>> blocked = new ArrayList<>();
            for (int i = 0; i < BLOCKED; i++) {
                long payer = i % 2 == 0 ? first : second;
                blocked.add(clients.submit(() -> offUs(UUID.randomUUID().toString(), payer)));
            }
            TimeUnit.MILLISECONDS.sleep(300);
            paymentsToBanksGoThrough(alice, 1_500);
            assertTurnedAway(blocked);
            holder.rollback();
        } finally {
            clients.shutdownNow();
        }
        assertThat(ApiFixtures.balance(http, first)).isEqualTo("100.00");
        assertThat(ApiFixtures.balance(http, second)).isEqualTo("100.00");
        ApiFixtures.rejectAll(http, jdbc, bank.code(), alice, 5);
    }

    private static void lockCustomers(Connection holder, long... accounts) throws SQLException {
        for (long account : accounts) {
            holder.createStatement().execute("SELECT 1 FROM account_balance WHERE account_id = " + account + " FOR UPDATE");
        }
    }

    private void paymentsToBanksGoThrough(long payer, int milliseconds) {
        for (int i = 0; i < 5; i++) {
            long started = System.nanoTime();
            assertThat(offUs(UUID.randomUUID().toString(), payer).getStatusCode().value()).isEqualTo(202);
            assertThat((System.nanoTime() - started) / 1_000_000).as("milliseconds").isLessThan(milliseconds);
        }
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

    private ResponseEntity<String> offUs(String key, long payer) {
        return ApiFixtures.pay(http, key, IdempotencyApiTest.offUsBody(payer, bank.code(), "B-100", "1.00"));
    }
}
