package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.ClearedPayments;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import java.util.Currency;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/** Input that is not what the contract asks for is refused with a problem detail that says what is wrong. */
@IntegrationTest
@Import(ClearedPayments.class)
class StrictInputTest {

    @LocalServerPort int port;
    @Autowired LedgerFixtures fixtures;
    @Autowired ClearedPayments currencies;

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

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "1", "true"})
    void anAmountThatIsNotAStringIsRefused(String amount) {
        assertProblem(pay("\"amount\": " + amount), 400, "invalid-request", "amount must be a string");
        assertProblem(post("/sim/accounts/" + alice + "/deposits", "{\"amount\": " + amount + "}"), 400, "invalid-request", "amount");
        assertThat(ApiFixtures.balance(http, alice)).isEqualTo("100.00");
    }

    @Test
    void aMisspelledFieldIsRefusedInsteadOfIgnored() {
        assertProblem(pay("\"amount\": \"1.00\", \"refrence\": \"invoice 7\""), 400, "invalid-request", "unknown field refrence");
        assertThat(ApiFixtures.balance(http, bob)).isEqualTo("0.00");
    }

    /** 1.9 must not become account 1. */
    @Test
    void anAccountIdWithAFractionIsRefused() {
        assertProblem(post("/payments", "{\"payerAccountId\": %d.9, \"payeeAccountId\": %d, \"amount\": \"1.00\", \"currency\": \"ZAR\"}"
                .formatted(alice, bob)), 400, "invalid-request", "payerAccountId");
        assertProblem(post("/payments", "{\"payerAccountId\": 99999999999999999999, \"payeeAccountId\": 1, \"amount\": \"1.00\", \"currency\": \"ZAR\"}"),
                400, "invalid-request", "payerAccountId");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\u0000", "\\u0007", "\\u001b[31m"})
    void controlCharactersAreRefused(String characters) {
        assertProblem(pay("\"amount\": \"1.00\", \"reference\": \"a" + characters + "\""), 400, "invalid-request", "reference");
        assertProblem(post("/payments", """
                {"payerAccountId": %d, "beneficiary": {"bankCode": "SIMA", "accountNumber": "B-100", "name": "a%s"},
                 "amount": "1.00", "currency": "ZAR"}""".formatted(alice, characters)), 400, "invalid-request", "beneficiary.name");
        assertProblem(post("/sim/accounts", "{\"currency\": \"ZAR\", \"name\": \"a" + characters + "\"}"), 400, "invalid-request", "name");
        assertProblem(report("\"RPT-" + characters + UUID.randomUUID() + "\"", ""), 400, "invalid-request", "messageId");
    }

    @Test
    void ordinaryTextInAnyLanguageIsAccepted() {
        assertThat(pay("\"amount\": \"1.00\", \"reference\": \"Rē'ō tša 7 🎉\\nline two\"").getStatusCode().value()).isEqualTo(201);
    }

    /** Banks may add fields to their messages. Refusing the whole report for that would leave payments open. */
    @Test
    void aFieldABankAddsToItsReportIsIgnored() {
        assertThat(report("\"RPT-" + UUID.randomUUID() + "\"", ", \"newField\": 1").getStatusCode().value()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "\"text\"", "null", ""})
    void aBodyThatIsNotAPaymentSaysNothingAboutTheCode(String body) {
        assertProblem(post("/payments", body), 400, "invalid-request", "");
        assertProblem(post("/participants/SIMA/status-reports", body), 400, "invalid-request", "");
    }

    @Test
    void aValueOutsideItsListSaysNothingAboutTheCode() {
        assertProblem(post("/ops/payments/" + UUID.randomUUID() + "/resolution",
                "{\"outcome\": \"MAYBE\", \"operator\": \"x\", \"reason\": \"y\"}"), 400, "invalid-request", "outcome");
        assertProblem(http.get().uri("/ops/unresolved-payments?olderThanSeconds=9223372036854775807").retrieve().toEntity(String.class),
                400, "invalid-request", "olderThanSeconds");
    }

    @Test
    void anAmountThatWouldOverflowABalanceIsRefusedAndTheAccountStillWorks() {
        Currency currency = currencies.unusedCurrency();
        long rich = fixtures.customer(currency, Long.MAX_VALUE - 5_000).id().value();
        long payer = fixtures.customer(currency, 100_000).id().value();

        assertProblem(post("/sim/accounts/" + rich + "/deposits", "{\"amount\": \"100.00\"}"), 422, "amount-out-of-range", "");
        String payment = "{\"payerAccountId\": %d, \"payeeAccountId\": %d, \"amount\": \"%s\", \"currency\": \"%s\"}";
        assertProblem(post("/payments", payment.formatted(payer, rich, "100.00", currency)), 422, "amount-out-of-range", "");
        assertThat(post("/payments", payment.formatted(payer, rich, "10.00", currency)).getStatusCode().value()).isEqualTo(201);
    }

    private ResponseEntity<String> pay(String fields) {
        return post("/payments", "{\"payerAccountId\": %d, \"payeeAccountId\": %d, \"currency\": \"ZAR\", %s}".formatted(alice, bob, fields));
    }

    private ResponseEntity<String> report(String messageId, String extra) {
        return post("/participants/SIMA/status-reports", """
                {"messageId": %s, "originalMessageId": "%s", "originalEndToEndId": "e", "transactionStatus": "ACSC"%s}
                """.formatted(messageId, UUID.randomUUID(), extra));
    }

    private ResponseEntity<String> post(String path, String body) {
        return http.post().uri(path).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(String.class);
    }

    private static void assertProblem(ResponseEntity<String> response, int status, String type, String detail) {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(status);
        assertThat(String.valueOf(response.getHeaders().getContentType())).startsWith("application/problem+json");
        assertThat(response.getBody()).contains("https://settle.dev/problems/" + type, detail)
                .doesNotContain("dev.settle.core", "dev.settle.messages", "java.", "jackson", "Exception", "through reference chain", "ERROR:");
    }
}
