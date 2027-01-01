package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.support.IntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** Opening accounts and putting synthetic money on them. Both write to the ledger, so they are as strict as payments. */
@IntegrationTest
class DepositApiTest {

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired InvariantChecker invariants;

    RestClient http;
    long account;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        account = ApiFixtures.openAccount(http, null);
    }

    @Test
    void aRepeatedDepositIsCreditedOnce() {
        String key = key();
        ResponseEntity<String> first = deposit(account, key, "50.00");
        assertThat(first.getStatusCode().value()).isEqualTo(204);
        assertThat(first.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");

        // The same amount written differently is the same request.
        for (String amount : List.of("50.00", "50.0", "50")) {
            ResponseEntity<String> again = deposit(account, key, amount);
            assertThat(again.getStatusCode().value()).isEqualTo(204);
            assertThat(again.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        }
        assertThat(ApiFixtures.balance(http, account)).isEqualTo("50.00");
    }

    @Test
    void aKeyUsedForAnotherDepositIsRefused() {
        String key = key();
        deposit(account, key, "50.00");
        long other = ApiFixtures.openAccount(http, null);
        assertProblem(deposit(account, key, "51.00"), 422, "idempotency-key-reused");
        assertProblem(deposit(other, key, "50.00"), 422, "idempotency-key-reused");
        assertThat(ApiFixtures.balance(http, account)).isEqualTo("50.00");
        assertThat(ApiFixtures.balance(http, other)).isEqualTo("0.00");
    }

    @Test
    void theSameDepositSentManyTimesAtOnceIsCreditedOnce() throws Exception {
        String key = key();
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Integer>> calls = IntStream.range(0, 20)
                    .<Callable<Integer>>mapToObj(i -> () -> deposit(account, key, "50.00").getStatusCode().value()).toList();
            for (var answer : clients.invokeAll(calls)) {
                assertThat(answer.get()).isIn(204, 409, 503); // 409 and 503 both say: try again
            }
        }
        assertThat(ApiFixtures.balance(http, account)).isEqualTo("50.00");
        assertThat(deposit(account, key, "50.00").getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
    }

    /** The client hangs up before it has read the answer, so it cannot know whether it worked. */
    @Test
    void aClientThatLostTheAnswerCanSendTheDepositAgain() throws Exception {
        String key = key();
        String body = "{\"amount\":\"50.00\"}";
        try (var socket = new java.net.Socket("localhost", port)) {
            socket.getOutputStream().write(("POST /sim/accounts/%d/deposits HTTP/1.1\r\nHost: localhost\r\nIdempotency-Key: %s\r\n"
                    .formatted(account, key) + "Content-Type: application/json\r\nContent-Length: " + body.length() + "\r\n\r\n" + body).getBytes());
            socket.getOutputStream().flush();
        }
        dev.settle.core.support.Await.until(() -> List.of(204).contains(deposit(account, key, "50.00").getStatusCode().value()));
        assertThat(ApiFixtures.balance(http, account)).isEqualTo("50.00");
    }

    @Test
    void aFailedDepositLeavesItsKeyFree() {
        String key = key();
        assertProblem(deposit(account, key, "0.00"), 422, "invalid-payment");
        assertThat(deposit(account, key, "5.00").getStatusCode().value()).isEqualTo(204);
        assertThat(ApiFixtures.balance(http, account)).isEqualTo("5.00");
    }

    @Test
    void aDepositWithoutAKeyIsRefused() {
        assertProblem(http.post().uri("/sim/accounts/{id}/deposits", account).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", "1.00")).retrieve().toEntity(String.class), 400, "invalid-request");
        assertThat(ApiFixtures.balance(http, account)).isEqualTo("0.00");
    }

    /** Money in transit belongs to payments, and the settlement account mirrors the central bank. */
    @Test
    void settlesOwnAccountsAcceptNoDeposits() {
        // Makes sure that two of them exist: the funding account and money in transit.
        ApiFixtures.deposit(http, account, "20.00");
        jdbc.sql("""
                INSERT INTO account (code, name, type, currency) VALUES ('IN-TRANSIT-ZAR', 'Payments in transit ZAR', 'LIABILITY', 'ZAR')
                ON CONFLICT (code) DO NOTHING
                """).update();
        List<Long> internal = jdbc.sql("SELECT id FROM account WHERE code IN ('IN-TRANSIT-ZAR', 'SIM-FUNDING-ZAR')").query(Long.class).list();
        assertThat(internal).hasSize(2);
        for (long id : internal) {
            assertProblem(deposit(id, key(), "10.00"), 422, "invalid-payment");
        }
        assertThat(invariants.check()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            0, 422
            0.00, 422
            -1.00, 400
            -0.01, 400
            '', 400
            ' ', 400
            1e3, 400
            0.001, 400
            1.999, 400
            1234567890123456, 400
            999999999999999.99, 204
            0.01, 204
            """)
    void amountsAtTheEdges(String amount, int status) {
        ResponseEntity<String> answer = deposit(account, key(), amount);
        assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(status);
        assertThat(ApiFixtures.balance(http, account)).isEqualTo(status == 204 ? amount : "0.00");
    }

    @ParameterizedTest
    @ValueSource(strings = {"XXX", "XTS", "XAU", "ABC", "zar", "ZA", "", "ZARR"})
    void aCurrencyThatIsNotMoneyIsRefused(String currency) {
        assertProblem(open(Map.of("name", "Alice", "currency", currency)), 400, "invalid-request");
    }

    @Test
    void aNameHasToSaySomethingAndHasALimit() {
        for (String name : List.of("", "   ", "\t\n", "a".repeat(141), "a".repeat(10_000))) {
            assertProblem(open(Map.of("name", name, "currency", "ZAR")), 400, "invalid-request");
        }
        assertThat(open(Map.of("name", "a".repeat(140), "currency", "ZAR")).getStatusCode().value()).isEqualTo(201);
        assertThat(open(Map.of("currency", "ZAR")).getStatusCode().value()).as("without a name").isEqualTo(201);
    }

    @ParameterizedTest
    @CsvSource({"0, 201", "100.00, 201", "999999999999999.99, 201", "-1, 400", "1.234, 400", "lots, 400"})
    void anOverdraftLimitIsAnAmount(String limit, int status) {
        ResponseEntity<String> answer = open(Map.of("currency", "ZAR", "overdraftLimit", limit));
        assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(status);
    }

    private ResponseEntity<String> open(Map<String, String> body) {
        return http.post().uri("/sim/accounts").contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> deposit(long to, String key, String amount) {
        return http.post().uri("/sim/accounts/{id}/deposits", to).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("amount", amount)).retrieve().toEntity(String.class);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static void assertProblem(ResponseEntity<String> answer, int status, String type) {
        assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(status);
        assertThat(answer.getBody()).contains("https://settle.dev/problems/" + type);
    }
}
