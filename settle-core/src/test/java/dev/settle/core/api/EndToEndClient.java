package dev.settle.core.api;

import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** Settle's public API as end-to-end tests use it. */
public final class EndToEndClient {

    private final RestClient http;

    public EndToEndClient(RestClient http) {
        this.http = http;
    }

    public long openAccount(String deposit) {
        return ApiFixtures.openAccount(http, deposit);
    }

    public String balance(long account) {
        return ApiFixtures.balance(http, account);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> payOffUs(long payer, String bankCode, String accountNumber, String name, String amount) {
        return http.post().uri("/payments")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("payerAccountId", payer, "amount", amount, "currency", "ZAR",
                        "beneficiary", Map.of("bankCode", bankCode, "accountNumber", accountNumber, "name", name)))
                .retrieve()
                .body(Map.class);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> payment(String id) {
        return http.get().uri("/payments/{id}", id).retrieve().body(Map.class);
    }

    public String paymentState(String id) {
        return (String) payment(id).get("state");
    }
}
