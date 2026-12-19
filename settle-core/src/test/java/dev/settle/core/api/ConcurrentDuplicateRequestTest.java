package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.PostgresTestcontainer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** In-flight duplicates: the same Idempotency-Key arriving while the first request is running. */
@IntegrationTest
class ConcurrentDuplicateRequestTest {

    static final int CLIENTS = 20;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {})
                .build();
    }

    @Test
    void simultaneousDuplicatesCreateOnePaymentAndAllGetTheSameResponse() throws Exception {
        long alice = ApiFixtures.openAccount(http, "1000.00");
        long bob = ApiFixtures.openAccount(http, null);
        String key = UUID.randomUUID().toString();

        List<ResponseEntity<String>> responses = sendTogether(CLIENTS,
                () -> ApiFixtures.pay(http, key, IdempotencyApiTest.body(alice, bob, "100.00")));

        assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode().value()).isEqualTo(201));
        assertThat(responses).extracting(ResponseEntity::getBody).containsOnly(responses.getFirst().getBody());
        assertThat(responses).filteredOn(r -> "false".equals(r.getHeaders().getFirst("Idempotent-Replayed"))).hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM payment WHERE payer_account_id = ?").param(alice)
                .query(Long.class).single()).isEqualTo(1);
        assertThat(ApiFixtures.balance(http, alice)).isEqualTo("900.00");
        assertThat(ApiFixtures.balance(http, bob)).isEqualTo("100.00");
    }

    @Test
    void duplicateThatWaitsTooLongGets409WithRetryAfterAndCanRetryLater() throws Exception {
        long alice = ApiFixtures.openAccount(http, "1000.00");
        long bob = ApiFixtures.openAccount(http, null);
        String key = UUID.randomUUID().toString();

        // Simulate a slow first request: hold an uncommitted key row in another transaction.
        try (Connection holder = PostgresTestcontainer.ownerConnection();
             PreparedStatement insert = holder.prepareStatement(
                     "INSERT INTO idempotency_key (scope, idempotency_key, fingerprint) VALUES (?, ?, ?)")) {
            insert.setString(1, PaymentController.SCOPE);
            insert.setString(2, key);
            insert.setString(3, "0".repeat(64));
            insert.executeUpdate();

            long started = System.nanoTime();
            ResponseEntity<String> waiting = ApiFixtures.pay(http, key, IdempotencyApiTest.body(alice, bob, "1.00"));
            long waitedMillis = (System.nanoTime() - started) / 1_000_000;

            assertThat(waiting.getStatusCode().value()).isEqualTo(409);
            assertThat(waiting.getHeaders().getFirst("Retry-After")).isEqualTo("1");
            assertThat(waitedMillis).isGreaterThanOrEqualTo(1_900);
            holder.rollback(); // the "slow request" fails and never commits
        }

        ResponseEntity<String> retry = ApiFixtures.pay(http, key, IdempotencyApiTest.body(alice, bob, "1.00"));
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(ApiFixtures.balance(http, bob)).isEqualTo("1.00");
    }

    private static <T> List<T> sendTogether(int n, java.util.concurrent.Callable<T> call) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }
}
