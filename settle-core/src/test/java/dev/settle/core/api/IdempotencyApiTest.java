package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** Invariant P2 over HTTP: one key, at most one payment and one financial effect. */
@IntegrationTest
class IdempotencyApiTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    RestClient http;
    long alice;
    long bob;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {})
                .build();
        alice = ApiFixtures.openAccount(http, "1000.00");
        bob = ApiFixtures.openAccount(http, null);
    }

    @Test
    void retryWithSameKeyAndBodyReturnsTheOriginalResponseAndMovesMoneyOnce() {
        String key = UUID.randomUUID().toString();

        ResponseEntity<String> first = ApiFixtures.pay(http, key, body(alice, bob, "100.00"));
        ResponseEntity<String> second = ApiFixtures.pay(http, key, body(alice, bob, "100.00"));

        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(second.getStatusCode().value()).isEqualTo(201);
        assertThat(second.getBody()).isEqualTo(first.getBody());
        assertThat(first.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
        assertThat(second.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(second.getHeaders().getLocation()).isEqualTo(first.getHeaders().getLocation());
        assertThat(ApiFixtures.balance(http, alice)).isEqualTo("900.00");
        assertThat(paymentsBetween(alice, bob)).isEqualTo(1);
    }

    @Test
    void equivalentBodyFormattingIsTheSameRequest() {
        String key = UUID.randomUUID().toString();
        ApiFixtures.pay(http, key, body(alice, bob, "10.5"));
        ResponseEntity<String> retry = ApiFixtures.pay(http, key, body(alice, bob, "10.50"));

        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(paymentsBetween(alice, bob)).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentBodyIsRejectedAndProcessesNothing() {
        String key = UUID.randomUUID().toString();
        ApiFixtures.pay(http, key, body(alice, bob, "100.00"));

        ResponseEntity<String> reused = ApiFixtures.pay(http, key, body(alice, bob, "999.00"));

        assertThat(reused.getStatusCode().value()).isEqualTo(422);
        assertThat(reused.getBody()).contains("idempotency-key-reused");
        assertThat(ApiFixtures.balance(http, alice)).isEqualTo("900.00");
        assertThat(paymentsBetween(alice, bob)).isEqualTo(1);
    }

    @Test
    void fieldsThatContainTheOldSeparatorDoNotMakeTwoRequestsEqual() {
        String key = UUID.randomUUID().toString();
        ResponseEntity<String> first = ApiFixtures.pay(http, key, toBank(alice, "A|10000|ZAR|B", "200.00", null));
        ResponseEntity<String> second = ApiFixtures.pay(http, key, toBank(alice, "A", "100.00", "B|20000|ZAR|"));

        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(second.getStatusCode().value()).isEqualTo(422);
        assertThat(second.getBody()).contains("idempotency-key-reused");
        assertThat(ApiFixtures.balance(http, alice)).isEqualTo("800.00");
    }

    /** Keys stored before V14 hold a fingerprint of the old form. A client may still retry them. */
    @Test
    void aKeyStoredWithTheOldFingerprintIsStillReplayedAndStillGuarded() throws Exception {
        String key = UUID.randomUUID().toString();
        String canonical = alice + "|" + bob + "||||10000|ZAR|";
        String old = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        jdbc.sql("""
                INSERT INTO idempotency_key (scope, idempotency_key, fingerprint, response_status, response_body, resource_id, completed_at)
                VALUES (?, ?, ?, 201, '{"stored":"earlier"}', 'x', now())
                """).params(PaymentController.SCOPE, key, old).update();

        ResponseEntity<String> retry = ApiFixtures.pay(http, key, body(alice, bob, "100.00"));
        ResponseEntity<String> other = ApiFixtures.pay(http, key, body(alice, bob, "100.01"));

        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(retry.getBody()).isEqualTo("{\"stored\":\"earlier\"}");
        assertThat(other.getStatusCode().value()).isEqualTo(422);
        assertThat(paymentsBetween(alice, bob)).isZero();
    }

    /**
     * The old fingerprint of these two requests is the same. The payment itself still says which of
     * them it was, so the other one is not answered with it.
     */
    @Test
    void anOldKeyIsComparedWithThePaymentItMade() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> request = toBank(alice, "A|10000|ZAR|B", "200.00", null);
        String body = ApiFixtures.pay(http, key, request).getBody();
        makeOld(key, alice + "||SIMA|B-100|A|10000|ZAR|B|20000|ZAR|");

        ResponseEntity<String> other = ApiFixtures.pay(http, key, toBank(alice, "A", "100.00", "B|20000|ZAR|"));
        ResponseEntity<String> retry = ApiFixtures.pay(http, key, request);

        assertThat(other.getStatusCode().value()).isEqualTo(422);
        assertThat(other.getBody()).contains("idempotency-key-reused");
        assertThat(retry.getStatusCode().value()).isEqualTo(202);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(retry.getBody()).isEqualTo(body);
        assertThat(ApiFixtures.balance(http, alice)).as("paid once").isEqualTo("800.00");
    }

    /** Every kind of payment an old key can stand for, with and without its optional texts. */
    @Test
    void everyOldKeyStillAnswersItsOwnRequest() {
        List<Map<String, Object>> requests = List.of(
                body(alice, bob, "1.00"), body(alice, bob, "5000.00"), // completed, and rejected for lack of money
                toBank(alice, null, "1.00", null), toBank(alice, "", "1.00", ""), toBank(alice, "Zoë 😀 | Co", "1.00", "ref|1"));
        for (Map<String, Object> request : requests) {
            String key = UUID.randomUUID().toString();
            String body = ApiFixtures.pay(http, key, request).getBody();
            makeOld(key, oldForm(request));

            ResponseEntity<String> retry = ApiFixtures.pay(http, key, request);

            assertThat(retry.getBody()).as(request.toString()).isEqualTo(body);
            assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        }
    }

    /** Turns a stored key into one from before V14. */
    private void makeOld(String key, String canonical) {
        assertThat(jdbc.sql("UPDATE idempotency_key SET fingerprint = ?, fingerprint_version = 1 WHERE scope = ? AND idempotency_key = ?")
                .params(sha256(canonical), PaymentController.SCOPE, key).update()).isEqualTo(1);
    }

    private static String oldForm(Map<String, Object> request) {
        Map<?, ?> beneficiary = (Map<?, ?>) request.getOrDefault("beneficiary", Map.of());
        return Stream.of(request.get("payerAccountId"), request.get("payeeAccountId"), beneficiary.get("bankCode"),
                        beneficiary.get("accountNumber"), beneficiary.get("name"),
                        new BigDecimal((String) request.get("amount")).movePointRight(2).toBigIntegerExact(), "ZAR", request.get("reference"))
                .map(field -> field == null ? "" : field.toString()).collect(Collectors.joining("|"));
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void rejectedPaymentIsAlsoReplayedNotRetried() {
        String key = UUID.randomUUID().toString();
        ResponseEntity<String> first = ApiFixtures.pay(http, key, body(alice, bob, "5000.00"));
        // Even after the payer is funded, a retry with the same key returns the original rejection.
        ApiFixtures.deposit(http, alice, "10000.00");
        ResponseEntity<String> retry = ApiFixtures.pay(http, key, body(alice, bob, "5000.00"));

        assertThat(first.getBody()).contains("\"REJECTED\"");
        assertThat(retry.getBody()).isEqualTo(first.getBody());
        assertThat(ApiFixtures.balance(http, bob)).isEqualTo("0.00");
    }

    @Test
    void validationFailureDoesNotConsumeTheKey() {
        String key = UUID.randomUUID().toString();
        ResponseEntity<String> invalid = ApiFixtures.pay(http, key, body(alice, Long.MAX_VALUE, "1.00"));
        ResponseEntity<String> corrected = ApiFixtures.pay(http, key, body(alice, bob, "1.00"));

        assertThat(invalid.getStatusCode().value()).isEqualTo(422);
        assertThat(corrected.getStatusCode().value()).isEqualTo(201);
        assertThat(corrected.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
    }

    @Test
    void keysAreIndependent() {
        ApiFixtures.pay(http, UUID.randomUUID().toString(), body(alice, bob, "1.00"));
        ApiFixtures.pay(http, UUID.randomUUID().toString(), body(alice, bob, "1.00"));
        assertThat(paymentsBetween(alice, bob)).isEqualTo(2);
    }

    @Test
    void offUsPaymentReturns202AndReplaysIdentically() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> request = offUsBody(alice, "SIMA", "B-100", "50.00");

        ResponseEntity<String> first = ApiFixtures.pay(http, key, request);
        ResponseEntity<String> retry = ApiFixtures.pay(http, key, request);

        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(first.getBody()).contains("\"bankCode\":\"SIMA\"");
        assertThat(retry.getStatusCode().value()).isEqualTo(202);
        assertThat(retry.getBody()).isEqualTo(first.getBody());
        assertThat(ApiFixtures.balance(http, alice)).isEqualTo("950.00");
    }

    @Test
    void unknownBankCodeIs422() {
        ResponseEntity<String> response = ApiFixtures.pay(http, UUID.randomUUID().toString(),
                offUsBody(alice, "NOBANK", "B-1", "1.00"));
        assertThat(response.getStatusCode().value()).isEqualTo(422);
    }

    static Map<String, Object> offUsBody(long payer, String bankCode, String account, String amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("payerAccountId", payer);
        body.put("beneficiary", Map.of("bankCode", bankCode, "accountNumber", account));
        body.put("amount", amount);
        body.put("currency", "ZAR");
        return body;
    }

    private static Map<String, Object> toBank(long payer, String beneficiaryName, String amount, String reference) {
        Map<String, Object> body = offUsBody(payer, "SIMA", "B-100", amount);
        Map<String, Object> beneficiary = new LinkedHashMap<>(Map.of("bankCode", "SIMA", "accountNumber", "B-100"));
        beneficiary.put("name", beneficiaryName);
        body.put("beneficiary", beneficiary);
        body.put("reference", reference);
        return body;
    }

    static Map<String, Object> body(long payer, long payee, String amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("payerAccountId", payer);
        body.put("payeeAccountId", payee);
        body.put("amount", amount);
        body.put("currency", "ZAR");
        return body;
    }

    long paymentsBetween(long payer, long payee) {
        return jdbc.sql("SELECT count(*) FROM payment WHERE payer_account_id = ? AND payee_account_id = ?")
                .params(payer, payee).query(Long.class).single();
    }
}
