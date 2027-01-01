package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

@IntegrationTest
class PaymentApiTest {

    @LocalServerPort
    int port;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}) // assert on status instead
                .build();
    }

    @Test
    void completedTransferReturns201WithLocationAndCanBeFetched() {
        long alice = openAccount("100.00");
        long bob = openAccount(null);

        ResponseEntity<Map> created = pay(UUID.randomUUID().toString(), alice, bob, "25.50");

        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(created.getBody()).containsEntry("state", "COMPLETED").containsEntry("amount", "25.50");
        String location = created.getHeaders().getLocation().toString();
        Map fetched = http.get().uri(location).retrieve().body(Map.class);
        assertThat(fetched).containsEntry("id", created.getBody().get("id"));
        assertThat(balance(alice)).isEqualTo("74.50");
        assertThat(balance(bob)).isEqualTo("25.50");
    }

    @Test
    void insufficientFundsReturns201WithRejectedState() {
        long alice = openAccount("10.00");
        long bob = openAccount(null);

        ResponseEntity<Map> created = pay(UUID.randomUUID().toString(), alice, bob, "10.01");

        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(created.getBody()).containsEntry("state", "REJECTED").containsEntry("rejectionReason", "INSUFFICIENT_FUNDS");
        assertThat(balance(alice)).isEqualTo("10.00");
    }

    @Test
    void missingIdempotencyKeyIs400() {
        ResponseEntity<Map> response = http.post().uri("/payments").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("payerAccountId", 1, "payeeAccountId", 2, "amount", "1.00", "currency", "ZAR"))
                .retrieve().toEntity(Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void malformedAmountStringsAre400() {
        long alice = openAccount("10.00");
        long bob = openAccount(null);
        assertThat(pay(UUID.randomUUID().toString(), alice, bob, "1.005").getStatusCode().value()).isEqualTo(400);
        assertThat(pay(UUID.randomUUID().toString(), alice, bob, "-1.00").getStatusCode().value()).isEqualTo(400);
        assertThat(pay(UUID.randomUUID().toString(), alice, bob, "1e3").getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void unknownAccountIs422ProblemDetails() {
        long alice = openAccount("10.00");
        ResponseEntity<Map> response = pay(UUID.randomUUID().toString(), alice, Long.MAX_VALUE, "1.00");
        assertThat(response.getStatusCode().value()).isEqualTo(422);
        assertThat(response.getHeaders().getContentType().toString()).contains("problem+json");
        assertThat(response.getBody()).containsEntry("type", "https://settle.dev/problems/invalid-payment");
    }

    @Test
    void unknownPaymentIs404() {
        assertThat(http.get().uri("/payments/" + UUID.randomUUID()).retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(404);
    }

    /** A-21. A new request is described too, or this fails. */
    @Test
    @SuppressWarnings("unchecked")
    void theApiDescriptionSaysWhatEveryRequestDoesAndWhatAnErrorLooksLike() {
        Map<String, Object> spec = http.get().uri("/v3/api-docs").retrieve().body(Map.class);
        assertThat((Map<String, Object>) spec.get("info")).containsEntry("title", "Settle").hasEntrySatisfying("description",
                text -> assertThat((String) text).contains("Idempotency-Key", "problem details"));
        Map<String, Object> problem = (Map<String, Object>) ((Map<String, Map<String, Object>>) spec.get("components")).get("schemas").get("Problem");
        assertThat(problem.toString()).contains("type", "title", "status", "detail");

        List<String> found = new ArrayList<>();
        ((Map<String, Map<String, Map<String, Object>>>) spec.get("paths")).forEach((path, methods) -> methods.forEach((method, operation) -> {
            String request = method.toUpperCase() + " " + path;
            found.add(request);
            assertThat(operation).as(request).containsKeys("summary", "tags");
            Map<String, Object> responses = (Map<String, Object>) operation.get("responses");
            assertThat(responses.keySet()).as(request).anyMatch(status -> status.startsWith("2") || status.startsWith("3")).anyMatch(status -> status.startsWith("4"));
            responses.forEach((status, response) -> {
                if (status.compareTo("400") >= 0) {
                    assertThat(response.toString()).as(request + " " + status).contains("application/problem+json");
                }
            });
        }));
        assertThat(ApiDescription.described()).as("also nothing that is gone").containsExactlyInAnyOrderElementsOf(found);
        Map<String, Object> pay = ((Map<String, Map<String, Map<String, Object>>>) spec.get("paths")).get("/payments").get("post");
        assertThat(pay.toString()).contains("name=Idempotency-Key, in=header, description", "required=true", "#/components/schemas/PaymentResponse");
    }

    ResponseEntity<Map> pay(String key, long payer, long payee, String amount) {
        return http.post().uri("/payments")
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("payerAccountId", payer, "payeeAccountId", payee, "amount", amount, "currency", "ZAR"))
                .retrieve()
                .toEntity(Map.class);
    }

    long openAccount(String deposit) {
        Map created = http.post().uri("/sim/accounts").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("currency", "ZAR")).retrieve().body(Map.class);
        long id = ((Number) created.get("id")).longValue();
        if (deposit != null) {
            http.post().uri("/sim/accounts/{id}/deposits", id).header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("amount", deposit)).retrieve().toBodilessEntity();
        }
        return id;
    }

    String balance(long account) {
        return (String) http.get().uri("/accounts/{id}", account).retrieve().body(Map.class).get("balance");
    }
}
