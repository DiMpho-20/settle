package dev.settle.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.settle.messages.CreditTransferInstruction;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** A deployed Settle only accepts status reports that carry the bank's shared secret. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "sim.settle-token=bank-secret")
class SettleTokenTest {

    @LocalServerPort
    int port;

    @Test
    void statusReportsCarryTheToken() throws Exception {
        List<String> tokens = new CopyOnWriteArrayList<>();
        HttpServer settle = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        settle.createContext("/participants/SIMA/status-reports", exchange -> {
            tokens.add(String.valueOf(exchange.getRequestHeaders().getFirst("Settle-Participant-Token")));
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        settle.start();
        try {
            RestClient http = RestClient.create("http://localhost:" + port);
            http.put().uri("/admin/settings").contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("settleUrl", "http://localhost:" + settle.getAddress().getPort(), "reportDelayMillis", 10))
                    .retrieve().toBodilessEntity();
            http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON)
                    .body(new CreditTransferInstruction("MSG-" + UUID.randomUUID(), Instant.now(),
                            UUID.randomUUID().toString(), "1.00", "ZAR", "Alice", "CUST-1", "SETTLE", "Bob", "B-100",
                            "SIMA", null, Instant.now().plusSeconds(20)))
                    .retrieve().toBodilessEntity();
            for (int i = 0; i < 100 && tokens.isEmpty(); i++) {
                TimeUnit.MILLISECONDS.sleep(20);
            }
            assertThat(tokens).isNotEmpty().allMatch("bank-secret"::equals);
        } finally {
            settle.stop(0);
        }
    }
}
