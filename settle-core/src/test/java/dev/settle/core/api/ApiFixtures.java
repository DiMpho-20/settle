package dev.settle.core.api;

import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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

    static String balance(RestClient http, long account) {
        return (String) http.get().uri("/accounts/{id}", account).retrieve().body(Map.class).get("balance");
    }
}
