package dev.settle.core.incoming;

import static dev.settle.core.support.IncomingMessages.instruction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.IncomingMessages;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.messages.CreditTransferInstruction;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** A payment from another bank goes back once, whatever goes wrong on the way. */
@IntegrationTest
@Import(IncomingMessages.class)
class ReturnIncomingTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @LocalServerPort int port;
    @Autowired IncomingMessages incoming;
    @Autowired ParticipantRegistry participants;
    @Autowired LedgerFixtures fixtures;
    @Autowired Ledger ledger;
    @Autowired JdbcClient jdbc;

    String bank;
    Account customer;
    RestClient http;

    @BeforeEach
    void setUp() {
        bank = "RET" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        // It answers nothing, so a return stays open until a report arrives.
        participants.upsert(bank, "Sending bank", "http://localhost:1");
        customer = fixtures.customer(ZAR, 0);
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
    }

    @Test
    void theMoneyGoesBackToTheAccountItCameFrom() {
        CreditTransferInstruction message = instruction(bank, customer.code(), "125.50", ZAR);
        IncomingPayment original = incoming.receive(message);

        ResponseEntity<Map<String, Object>> answer = giveBack(original, "key-1");

        assertThat(answer.getStatusCode().value()).isEqualTo(202);
        assertThat(answer.getBody()).containsEntry("state", "PENDING").containsEntry("requestedBy", "dineo").containsEntry("reason", "sent by mistake");
        assertThat(fixtures.holderBalance(customer)).as("gone from the customer at once").isZero();
        UUID payment = UUID.fromString((String) answer.getBody().get("paymentId"));
        assertThat(jdbc.sql("SELECT creditor_agent, creditor_account, creditor_name, amount, reference FROM payment WHERE id = ?").param(payment).query().singleRow())
                .containsEntry("creditor_agent", bank).containsEntry("creditor_account", "B-7").containsEntry("creditor_name", "Naledi Mokoena")
                .containsEntry("amount", 12_550L).containsEntry("reference", "Return of " + message.endToEndId());

        report(payment, "ACSC", null);

        assertThat(history(original)).singleElement().satisfies(made -> assertThat(made).containsEntry("state", "RETURNED"));
        assertThat(incomingState(original)).as("what happened stays as it happened").isEqualTo("CREDITED");
        assertThat(giveBack(original, "key-2").getStatusCode().value()).as("never twice").isEqualTo(409);
    }

    @Test
    void theSameRequestAgainGetsTheSameAnswerAndNoSecondPayment() {
        IncomingPayment original = received("10.00");
        fund("10.00");

        ResponseEntity<Map<String, Object>> first = giveBack(original, "again");
        ResponseEntity<Map<String, Object>> second = giveBack(original, "again");

        assertThat(second.getStatusCode()).isEqualTo(first.getStatusCode());
        assertThat(second.getBody()).isEqualTo(first.getBody());
        assertThat(second.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(fixtures.holderBalance(customer)).isEqualTo(1_000);
    }

    @Test
    void ofManyRequestsAtOnceOnlyOneReturnsIt() {
        IncomingPayment original = received("10.00");
        fund("90.00");

        List<Integer> statuses = IntStream.range(0, 12)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> giveBack(original, "race-" + i).getStatusCode().value(), r -> Thread.ofVirtual().start(r)))
                .toList().stream().map(CompletableFuture::join).toList();

        assertThat(statuses).filteredOn(status -> status == 202).hasSize(1);
        assertThat(statuses).filteredOn(status -> status != 202).containsOnly(409);
        assertThat(fixtures.holderBalance(customer)).isEqualTo(9_000);
    }

    @Test
    void whenTheBankRefusesTheCustomerHasTheMoneyAgainAndItCanBeTriedAgain() {
        IncomingPayment original = received("10.00");
        UUID refused = UUID.fromString((String) giveBack(original, "first").getBody().get("paymentId"));
        assertThat(giveBack(original, "too-soon").getStatusCode().value()).as("the first is still open").isEqualTo(409);

        report(refused, "RJCT", "AC04");
        assertThat(fixtures.holderBalance(customer)).isEqualTo(1_000);
        assertThat(history(original)).singleElement().satisfies(made -> assertThat(made).containsEntry("state", "FAILED"));

        assertThat(giveBack(original, "second").getStatusCode().value()).isEqualTo(202);
        assertThat(history(original)).extracting(made -> made.get("state")).containsExactly("FAILED", "PENDING");
        assertThat(fixtures.holderBalance(customer)).isZero();
    }

    @Test
    void moneyThatWasSpentCannotBeReturned() {
        IncomingPayment original = received("10.00");
        long friend = fixtures.customer(ZAR, 0).id().value();
        http.post().uri("/payments").header("Idempotency-Key", "spend-" + bank).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("payerAccountId", customer.id().value(), "payeeAccountId", friend, "amount", "0.01", "currency", "ZAR")).retrieve().toBodilessEntity();

        ResponseEntity<Map<String, Object>> answer = giveBack(original, "late");

        assertThat(answer.getStatusCode().value()).isEqualTo(201);
        assertThat(answer.getBody()).containsEntry("state", "FAILED").containsEntry("failure", "INSUFFICIENT_FUNDS");
        assertThat(fixtures.holderBalance(customer)).isEqualTo(999);
        fund("0.01");
        assertThat(giveBack(original, "funded").getStatusCode().value()).isEqualTo(202);
    }

    @Test
    void whatWasNeverCreditedHasNothingToReturn() {
        IncomingPayment rejected = incoming.receive(instruction(bank, "CUST-NOBODY", "10.00", ZAR));
        assertThat(giveBack(rejected, "none").getStatusCode().value()).isEqualTo(409);
        assertThat(http.post().uri("/ops/incoming-payments/{id}/return", UUID.randomUUID()).header("Idempotency-Key", "absent").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("operator", "dineo", "reason", "x")).retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(404);
        IncomingPayment original = received("10.00");
        assertThat(http.post().uri("/ops/incoming-payments/{id}/return", original.id()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("operator", "dineo", "reason", "x")).retrieve().toBodilessEntity().getStatusCode().value()).as("without a key").isEqualTo(400);
        assertThat(http.post().uri("/ops/incoming-payments/{id}/return", original.id()).header("Idempotency-Key", "blank").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("operator", "dineo", "reason", " ")).retrieve().toBodilessEntity().getStatusCode().value()).as("without a reason").isEqualTo(422);
    }

    /** The rules of V34, for a mistake in the code above them. */
    @Test
    void theDatabaseRefusesASecondReturnAndOneToSomewhereElse() {
        IncomingPayment original = received("10.00");
        IncomingPayment same = received("10.00");
        UUID payment = UUID.fromString((String) giveBack(original, "first").getBody().get("paymentId"));
        UUID another = UUID.fromString((String) giveBack(same, "other").getBody().get("paymentId"));
        assertThatThrownBy(() -> insert(original.id(), another)).hasMessageContaining("is being returned already");

        IncomingPayment larger = received("11.00");
        assertThatThrownBy(() -> insert(larger.id(), payment)).hasMessageContaining("does not return incoming payment");
        IncomingPayment third = received("10.00");
        String elsewhere = (String) http.post().uri("/payments").header("Idempotency-Key", "elsewhere-" + bank).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("payerAccountId", customer.id().value(), "beneficiary", Map.of("bankCode", bank, "accountNumber", "ELSEWHERE"), "amount", "10.00", "currency", "ZAR"))
                .retrieve().body(Map.class).get("id");
        assertThatThrownBy(() -> insert(third.id(), UUID.fromString(elsewhere))).hasMessageContaining("does not return incoming payment");
        IncomingPayment rejected = incoming.receive(instruction(bank, "CUST-NOBODY", "10.00", ZAR));
        assertThatThrownBy(() -> insert(rejected.id(), payment)).hasMessageContaining("was never credited");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM incoming_payment_return").update()).hasMessageContaining("permission denied");
    }

    private void insert(UUID original, UUID payment) {
        jdbc.sql("INSERT INTO incoming_payment_return (incoming_payment_id, payment_id, operator, reason) VALUES (?, ?, 'x', 'x')").params(original, payment).update();
    }

    private IncomingPayment received(String amount) {
        return incoming.receive(instruction(bank, customer.code(), amount, ZAR));
    }

    private void fund(String amount) {
        received(amount);
    }

    private ResponseEntity<Map<String, Object>> giveBack(IncomingPayment original, String key) {
        return http.post().uri("/ops/incoming-payments/{id}/return", original.id()).header("Idempotency-Key", key + "-" + bank)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("operator", "dineo", "reason", "sent by mistake"))
                .retrieve().toEntity(new org.springframework.core.ParameterizedTypeReference<>() {});
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> history(IncomingPayment original) {
        return (List<Map<String, Object>>) http.get().uri("/ops/incoming-payments/{id}", original.id()).retrieve().body(Map.class).get("returns");
    }

    private String incomingState(IncomingPayment original) {
        return jdbc.sql("SELECT state FROM incoming_payment WHERE id = ?").param(original.id()).query(String.class).single();
    }

    private void report(UUID payment, String status, String reason) {
        // It is written just after the answer to the request.
        String message = Awaitility.await().until(() -> jdbc.sql("SELECT message_id FROM payment_instruction WHERE payment_id = ?")
                .param(payment).query(String.class).optional(), Optional::isPresent).orElseThrow();
        ResponseEntity<String> answer = http.post().uri("/participants/{code}/status-reports", bank).contentType(MediaType.APPLICATION_JSON).body("""
                {"messageId": "RPT-%s", "originalMessageId": "%s", "originalEndToEndId": "%s", "transactionStatus": "%s", "statusReason": %s}
                """.formatted(UUID.randomUUID(), message, payment, status, reason == null ? "null" : "\"" + reason + "\"")).retrieve().toEntity(String.class);
        assertThat(answer.getBody()).contains("\"APPLIED\"");
    }
}
