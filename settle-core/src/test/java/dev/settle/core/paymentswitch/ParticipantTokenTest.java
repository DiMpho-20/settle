package dev.settle.core.paymentswitch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.ObservationRegistry;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** A participant on the public internet is only usable with the shared token, so Settle sends it. */
class ParticipantTokenTest {

    @Test
    void everyCallCarriesTheTokenWhenOneIsSet() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer bank = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        bank.createContext("/", exchange -> {
            seen.add(exchange.getRequestURI().getPath() + " "
                    + exchange.getRequestHeaders().getFirst(ParticipantClient.TOKEN_HEADER));
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        bank.start();
        try {
            Participant participant = new Participant("SIMA", "Bank",
                    URI.create("http://localhost:" + bank.getAddress().getPort()));
            var client = new ParticipantClient(new SwitchProperties("SETTLE", List.of(), Duration.ofSeconds(2), null, null),
                    JsonMapper.builder().build(), "bank-secret", ObservationRegistry.NOOP);

            assertThat(client.ping(participant)).isTrue();
            client.send(participant, UUID.randomUUID(), "{}");

            assertThat(seen).containsExactly("/actuator/health bank-secret", "/instructions bank-secret");
        } finally {
            bank.stop(0);
        }
    }

    @Test
    void noTokenMeansNoHeader() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer bank = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        bank.createContext("/", exchange -> {
            seen.add(String.valueOf(exchange.getRequestHeaders().getFirst(ParticipantClient.TOKEN_HEADER)));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        bank.start();
        try {
            Participant participant = new Participant("SIMA", "Bank",
                    URI.create("http://localhost:" + bank.getAddress().getPort()));
            new ParticipantClient(new SwitchProperties("SETTLE", List.of(), Duration.ofSeconds(2), null, null),
                    JsonMapper.builder().build(), "", ObservationRegistry.NOOP).ping(participant);
            assertThat(seen).containsExactly("null");
        } finally {
            bank.stop(0);
        }
    }
}
