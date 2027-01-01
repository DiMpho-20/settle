package dev.settle.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/** The limits as they stand behind Render's proxies, with the addresses from render.yaml. */
@IntegrationTest
@TestPropertySource(properties = {
        "settle.security.enabled=true",
        "settle.security.operator-username=operator",
        "settle.security.operator-password=correct horse battery",
        "settle.security.participant-token=bank-secret",
        "settle.security.guest.enabled=true",
        "server.forward-headers-strategy=native",
        "settle.http.limits.all.burst=20", "settle.http.limits.all.per-minute=1",
        "settle.http.limits.changes.burst=3", "settle.http.limits.changes.per-minute=1",
        "settle.http.limits.checks.burst=2", "settle.http.limits.checks.per-minute=1"})
class RequestLimitTest {

    private static final String CLOUDFLARE = "172.70.1.2";
    private static final String BASIC = "Basic " + Base64.getEncoder().encodeToString("operator:correct horse battery".getBytes(StandardCharsets.UTF_8));

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void proxiesFromTheBlueprint(DynamicPropertyRegistry registry) throws IOException {
        Path blueprint = Files.exists(Path.of("render.yaml")) ? Path.of("render.yaml") : Path.of("../render.yaml");
        Matcher value = Pattern.compile("SERVER_TOMCAT_REMOTEIP_TRUSTED_PROXIES\\s+value: \"([^\"]+)\"").matcher(Files.readString(blueprint));
        assertThat(value.find()).isTrue();
        registry.add("server.tomcat.remoteip.trusted-proxies", () -> value.group(1));
    }

    @Test
    void aVisitorWhoAsksTooMuchHasToWaitAndOthersDoNot() throws Exception {
        for (int i = 0; i < 20; i++) {
            assertThat(get("/login/options", "203.0.113.1").statusCode()).isEqualTo(200);
        }
        HttpResponse<String> refused = get("/login/options", "203.0.113.1");
        assertThat(refused.statusCode()).isEqualTo(429);
        assertThat(Integer.parseInt(refused.headers().firstValue("Retry-After").orElseThrow())).isBetween(1, 60);
        assertThat(refused.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(refused.body()).contains("\"type\":\"https://settle.dev/problems/too-many-requests\"");
        assertThat(get("/login/options", "203.0.113.2").statusCode()).isEqualTo(200);
    }

    /** A caller can write any address into the header. The proxies add the true one behind it. */
    @Test
    void inventedAddressesAreNotBelieved() throws Exception {
        int refused = 0;
        for (int i = 0; i < 25; i++) {
            refused += get("/login/options", "192.0.2." + i + ", 203.0.113.3, " + CLOUDFLARE).statusCode() == 429 ? 1 : 0;
        }
        assertThat(refused).isEqualTo(5);
        assertThat(get("/login/options", "203.0.113.3, 203.0.113.4, " + CLOUDFLARE).statusCode()).as("another visitor through the same proxy").isEqualTo(200);
    }

    @Test
    void changesAndChecksHaveLimitsOfTheirOwn() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(post("/login/guest", "203.0.113.5").statusCode()).as("no CSRF token").isEqualTo(403);
        }
        assertThat(post("/login/guest", "203.0.113.5").statusCode()).isEqualTo(429);
        for (int i = 0; i < 2; i++) {
            assertThat(send(request("/ops/invariants", "203.0.113.6").header("Authorization", BASIC)).statusCode()).isEqualTo(200);
        }
        assertThat(send(request("/ops/invariants", "203.0.113.6").header("Authorization", BASIC)).statusCode()).isEqualTo(429);
        assertThat(send(request("/ops/desk", "203.0.113.6").header("Authorization", BASIC)).statusCode()).isEqualTo(200);
    }

    @Test
    void banksAreAlwaysHeard() throws Exception {
        for (int i = 0; i < 30; i++) {
            assertThat(send(request("/participants/SIMA/instructions/MSG-unknown", "203.0.113.7").header("Settle-Participant-Token", "bank-secret"))
                    .statusCode()).isEqualTo(404);
        }
    }

    private HttpResponse<String> get(String path, String forwardedFor) throws Exception {
        return send(request(path, forwardedFor));
    }

    private HttpResponse<String> post(String path, String forwardedFor) throws Exception {
        return send(request(path, forwardedFor).POST(HttpRequest.BodyPublishers.noBody()));
    }

    private HttpRequest.Builder request(String path, String forwardedFor) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("X-Forwarded-For", forwardedFor);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
