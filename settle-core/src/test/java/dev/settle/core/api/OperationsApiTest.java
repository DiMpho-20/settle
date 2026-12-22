package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClient;

@IntegrationTest
class OperationsApiTest {

    @LocalServerPort
    int port;

    @Autowired
    ParticipantRegistry participants;

    RestClient http;
    EndToEndClient settle;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        settle = new EndToEndClient(http);
        participants.upsert("OPSTEST", "Unreachable bank", "http://localhost:1");
    }

    @Test
    void listsAnUnresolvedPaymentOnceItIsOldEnough() {
        String payment = (String) settle.payOffUs(settle.openAccount("10.00"), "OPSTEST", "X-1", "Bob", "4.00").get("id");
        Await.until(() -> "UNKNOWN".equals(settle.paymentState(payment)));

        assertThat(unresolved(3600)).noneMatch(row -> payment.equals(row.get("paymentId")));
        assertThat(unresolved(0)).filteredOn(row -> payment.equals(row.get("paymentId"))).singleElement()
                .satisfies(row -> assertThat(row)
                        .containsEntry("bankCode", "OPSTEST")
                        .containsEntry("amount", "4.00")
                        .containsEntry("delivery", "CONNECTION_ERROR")
                        .containsEntry("enquiries", 0)
                        .containsEntry("explanation", "waiting for the beneficiary bank"));
    }

    @Test
    void negativeAgeIs400() {
        assertThat(http.get().uri("/ops/unresolved-payments?olderThanSeconds=-1").retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(400);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> unresolved(long olderThanSeconds) {
        return http.get().uri("/ops/unresolved-payments?olderThanSeconds={s}", olderThanSeconds)
                .retrieve().body(List.class);
    }
}
