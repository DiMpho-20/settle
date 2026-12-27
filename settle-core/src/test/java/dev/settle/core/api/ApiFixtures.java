package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.Await;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** HTTP helpers for API tests. */
final class ApiFixtures {

    private ApiFixtures() {}

    static long openAccount(RestClient http, String deposit) {
        Map<?, ?> created = http.post().uri("/sim/accounts").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("currency", "ZAR")).retrieve().body(Map.class);
        long id = ((Number) created.get("id")).longValue();
        if (deposit != null) {
            deposit(http, id, deposit);
        }
        return id;
    }

    static void deposit(RestClient http, long account, String amount) {
        http.post().uri("/sim/accounts/{id}/deposits", account).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", amount)).retrieve().toBodilessEntity();
    }

    static ResponseEntity<String> pay(RestClient http, String key, Map<String, Object> body) {
        return http.post().uri("/payments")
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toEntity(String.class);
    }

    /**
     * The reports with which SIMA, which does not run in these tests, would reject the payer's open
     * payments. Waits until Settle has made all their instructions, because a report names one.
     */
    static List<String> rejections(JdbcClient jdbc, long payer, int payments) {
        Supplier<List<String>> reports = () -> jdbc.sql("""
                        SELECT p.id AS payment, i.message_id AS message
                          FROM payment p JOIN payment_instruction i ON i.payment_id = p.id
                         WHERE p.payer_account_id = ? AND p.state IN ('ACCEPTED', 'ROUTED', 'UNKNOWN')
                        """)
                .param(payer)
                .query((row, n) -> """
                        {"messageId": "RPT-%s", "originalMessageId": "%s", "originalEndToEndId": "%s", "transactionStatus": "RJCT", "statusReason": "AC04"}
                        """.formatted(UUID.randomUUID(), row.getString("message"), row.getString("payment")))
                .list();
        Await.until(() -> reports.get().size() == payments);
        return reports.get();
    }

    static ResponseEntity<String> report(RestClient http, String report) {
        return http.post().uri("/participants/SIMA/status-reports").contentType(MediaType.APPLICATION_JSON).body(report)
                .retrieve().toEntity(String.class);
    }

    /** Ends the payer's payments. Many open ones would crowd others out of the operators' lists in later tests. */
    static void rejectAll(RestClient http, JdbcClient jdbc, long payer, int payments) {
        rejections(jdbc, payer, payments)
                .forEach(report -> assertThat(report(http, report).getBody()).contains("\"APPLIED\""));
    }

    static String balance(RestClient http, long account) {
        return (String) http.get().uri("/accounts/{id}", account).retrieve().body(Map.class).get("balance");
    }
}
