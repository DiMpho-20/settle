package dev.settle.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** A bank starts as its profile says, can be told otherwise, and goes back to it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"sim.profile=unavailable", "sim.settle-url=http://localhost:1"})
class BankProfileTest {

    @LocalServerPort
    int port;

    @Test
    void anUnavailableBankTakesNothingInUntilItIsToldTo() {
        RestClient http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        assertThat(send(http, "MSG-1")).isEqualTo(503);
        assertThat(status(http, "/instructions/MSG-1")).as("it does not even say that it has nothing").isEqualTo(503);
        assertThat(status(http, "/statements?currency=ZAR&from=2026-01-01T00:00:00Z&to=2026-01-02T00:00:00Z")).isEqualTo(503);

        http.put().uri("/admin/behaviour").contentType(MediaType.APPLICATION_JSON).body(Map.of()).retrieve().toBodilessEntity();
        assertThat(status(http, "/instructions/MSG-1")).as("never received").isEqualTo(404);
        assertThat(send(http, "MSG-2")).isEqualTo(202);

        http.delete().uri("/admin/behaviour").retrieve().toBodilessEntity();
        assertThat(send(http, "MSG-3")).isEqualTo(503);
    }

    private static int status(RestClient http, String uri) {
        return http.get().uri(uri).retrieve().toBodilessEntity().getStatusCode().value();
    }

    private static int send(RestClient http, String messageId) {
        return http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("messageId", messageId, "endToEndId", "E-" + messageId, "amount", "1.00", "currency", "ZAR",
                        "creditorAccount", "B-100", "creditorAgent", "SIMA"))
                .retrieve().toBodilessEntity().getStatusCode().value();
    }
}
