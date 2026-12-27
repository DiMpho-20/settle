package dev.settle.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

/** Settle as deployed: an operator login in front of everything, a token for participant banks. */
@IntegrationTest
@TestPropertySource(properties = {
        "settle.security.enabled=true",
        "settle.security.operator-username=operator",
        "settle.security.operator-password=correct horse battery",
        "settle.security.participant-token=bank-secret"})
class OperatorLoginTest {

    static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString("operator:correct horse battery".getBytes(StandardCharsets.UTF_8));

    @LocalServerPort
    int port;

    CookieManager cookies;
    HttpClient browser;

    @BeforeEach
    void newBrowser() {
        cookies = new CookieManager();
        browser = HttpClient.newBuilder().cookieHandler(cookies).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Test
    void healthCheckAndSignInPageNeedNoLogin() throws Exception {
        assertThat(get("/actuator/health").statusCode()).isEqualTo(200);
        assertThat(get("/actuator/health/jobs").statusCode()).isEqualTo(200);
        assertThat(get("/console/login.html").statusCode()).isEqualTo(200);
        for (String asset : new String[] {"/console/console.css", "/console/login.js", "/console/common.js"}) {
            assertThat(get(asset).statusCode()).as(asset).isEqualTo(200);
        }
    }

    @Test
    void aBrowserIsSentToSignInAndTheConsoleGetsA401() throws Exception {
        HttpResponse<String> page = send(request("/console/desk.html").header("Accept", "text/html,*/*;q=0.8").GET());
        assertThat(page.statusCode()).isEqualTo(302);
        assertThat(page.headers().firstValue("Location").orElseThrow()).endsWith("/console/login.html");

        HttpResponse<String> fetch = send(request("/ops/desk").header("X-Requested-With", "fetch").GET());
        assertThat(fetch.statusCode()).isEqualTo(401);
    }

    @Test
    void everyOtherEndpointNeedsTheLogin() throws Exception {
        for (String path : new String[] {"/payments/" + UUID.randomUUID(), "/accounts/1", "/ops/dead-letters",
                "/sim/banks/SIMA/accounts/B-100", "/swagger-ui.html", "/v3/api-docs", "/session",
                "/actuator/prometheus"}) {
            assertThat(send(request(path).header("X-Requested-With", "fetch").GET()).statusCode())
                    .as(path).isEqualTo(401);
        }
    }

    @Test
    void scriptsUseBasicAuthWithoutACsrfToken() throws Exception {
        assertThat(send(request("/ops/desk").header("Authorization", BASIC).GET()).statusCode()).isEqualTo(200);
        HttpResponse<String> created = send(request("/sim/accounts").header("Authorization", BASIC)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"currency\":\"ZAR\"}")));
        assertThat(created.statusCode()).isEqualTo(201);

        String wrong = "Basic " + Base64.getEncoder().encodeToString("operator:guess".getBytes(StandardCharsets.UTF_8));
        assertThat(send(request("/ops/desk").header("Authorization", wrong).GET()).statusCode()).isEqualTo(401);
    }

    @Test
    void signingInGivesASessionWhoseChangesNeedTheCsrfToken() throws Exception {
        signIn("correct horse battery");

        assertThat(send(request("/session").GET()).body()).contains("\"loginRequired\":true", "\"user\":\"operator\"");

        HttpRequest.Builder withoutToken = request("/sim/accounts").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"currency\":\"ZAR\"}"));
        assertThat(send(withoutToken).statusCode()).isEqualTo(403);

        HttpRequest.Builder withToken = request("/sim/accounts").header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", csrfCookie())
                .POST(HttpRequest.BodyPublishers.ofString("{\"currency\":\"ZAR\"}"));
        assertThat(send(withToken).statusCode()).isEqualTo(201);
    }

    @Test
    void aWrongPasswordIsSentBackToSignIn() throws Exception {
        HttpResponse<String> response = signIn("not the password");
        assertThat(response.headers().firstValue("Location").orElseThrow()).contains("/console/login.html?error");
        assertThat(send(request("/session").header("X-Requested-With", "fetch").GET()).statusCode()).isEqualTo(401);
    }

    @Test
    void statusReportsNeedTheParticipantToken() throws Exception {
        String report = """
                {"messageId":"RPT-%s","creationDateTime":"2026-12-22T10:00:00Z","originalMessageId":"%s",
                 "originalEndToEndId":"%s","transactionStatus":"ACSC"}
                """.formatted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        assertThat(postReport(report, null).statusCode()).isEqualTo(401);
        assertThat(postReport(report, "wrong").statusCode()).isEqualTo(401);
        HttpResponse<String> accepted = postReport(report, "bank-secret");
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(accepted.body()).contains("UNMATCHED");
    }

    private HttpResponse<String> signIn(String password) throws Exception {
        get("/console/login.html"); // sets the XSRF-TOKEN cookie
        String form = "username=operator&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        HttpResponse<String> response = send(request("/login")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-XSRF-TOKEN", csrfCookie())
                .POST(HttpRequest.BodyPublishers.ofString(form)));
        assertThat(response.statusCode()).isEqualTo(302);
        return response;
    }

    private HttpResponse<String> postReport(String body, String token) throws Exception {
        HttpRequest.Builder request = request("/participants/SIMA/status-reports")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header(ParticipantAuthentication.HEADER, token);
        }
        return send(request);
    }

    private String csrfCookie() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals("XSRF-TOKEN")).map(HttpCookie::getValue).findFirst().orElseThrow();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return send(request(path).GET());
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return browser.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
