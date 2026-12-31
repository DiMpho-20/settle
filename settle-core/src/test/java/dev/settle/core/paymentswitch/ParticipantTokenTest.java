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

    static final SwitchProperties NO_BANKS = new SwitchProperties("SETTLE", List.of(), Duration.ofSeconds(2), null, null);

    @Test
    void aBankWithASecretOfItsOwnCannotSpeakForAnother() {
        var banks = new SwitchProperties("SETTLE", List.of(
                new SwitchProperties.ParticipantConfig("SIMA", "A", "http://a", "secret of A"),
                new SwitchProperties.ParticipantConfig("SIMB", "B", "http://b", "secret of B"),
                new SwitchProperties.ParticipantConfig("SIMC", "C", "http://c", " ")), null, null, null);
        var tokens = new ParticipantTokens(banks, "common");

        assertThat(tokens.accepts("SIMA", "secret of A")).isTrue();
        assertThat(tokens.accepts("SIMB", "secret of A")).isFalse();
        assertThat(tokens.accepts("SIMA", "common")).as("the common one is not enough for a bank with its own").isFalse();
        assertThat(tokens.accepts("SIMC", "common")).isTrue();
        assertThat(tokens.accepts("SIMC", "secret of A")).isFalse();
        assertThat(tokens.accepts("NEW", "common")).isTrue();
        assertThat(tokens.accepts("SIMA", null)).isFalse();
        assertThat(banks.toString()).as("secrets stay out of logs").doesNotContain("secret of");
    }

    @Test
    void aBankWithoutAnAddressIsNotUsed() {
        var banks = new SwitchProperties("SETTLE", List.of(
                new SwitchProperties.ParticipantConfig("SIMA", "A", "http://a", null),
                new SwitchProperties.ParticipantConfig("SIMB", "B", "", null)), null, null, null);
        assertThat(banks.participants()).extracting(SwitchProperties.ParticipantConfig::code).containsExactly("SIMA");
    }

    @Test
    void everyCallCarriesTheTokenWhenOneIsSet() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer bank = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        bank.createContext("/", exchange -> {
            seen.add(exchange.getRequestURI().getPath() + " "
                    + exchange.getRequestHeaders().getFirst(ParticipantTokens.HEADER));
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        bank.start();
        try {
            Participant participant = new Participant("SIMA", "Bank",
                    URI.create("http://localhost:" + bank.getAddress().getPort()));
            var client = new ParticipantClient(NO_BANKS,
                    JsonMapper.builder().build(), new ParticipantTokens(NO_BANKS, "bank-secret"), ObservationRegistry.NOOP);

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
            seen.add(String.valueOf(exchange.getRequestHeaders().getFirst(ParticipantTokens.HEADER)));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        bank.start();
        try {
            Participant participant = new Participant("SIMA", "Bank",
                    URI.create("http://localhost:" + bank.getAddress().getPort()));
            new ParticipantClient(NO_BANKS,
                    JsonMapper.builder().build(), new ParticipantTokens(NO_BANKS, ""), ObservationRegistry.NOOP).ping(participant);
            assertThat(seen).containsExactly("null");
        } finally {
            bank.stop(0);
        }
    }
}
