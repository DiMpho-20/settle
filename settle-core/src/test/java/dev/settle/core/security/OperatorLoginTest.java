package dev.settle.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.paymentswitch.ParticipantTokens;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.MutableClock;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.simple.JdbcClient;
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

    @Autowired
    MutableClock clock;

    @Autowired
    JdbcClient jdbc;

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
        for (String asset : new String[] {"/home/entry.css", "/home/flower.js", "/console/login.js", "/console/common.js"}) {
            assertThat(get(asset).statusCode()).as(asset).isEqualTo(200);
        }
    }

    /** Files are kept and compared, answers about money are never kept. */
    @Test
    void browsersKeepFilesAndNotAnswers() throws Exception {
        for (String file : new String[] {"/home/entry.css", "/console/common.js", "/console/login.html"}) {
            HttpResponse<String> first = get(file);
            assertThat(first.headers().firstValue("Cache-Control")).as(file).hasValue("no-cache, private");
            String tag = first.headers().firstValue("ETag").orElseThrow();
            assertThat(send(request(file).header("If-None-Match", tag).GET()).statusCode()).as(file).isEqualTo(304);
            assertThat(send(request(file).header("If-None-Match", "\"another\"").GET()).statusCode()).as(file).isEqualTo(200);
        }
        assertThat(get("/console/schibsted-grotesk.woff2").headers().firstValue("Cache-Control")).hasValue("max-age=2592000, private");
        for (String path : new String[] {"/ops/desk", "/session", "/ops/invariants"}) {
            HttpResponse<String> answer = send(request(path).header("Authorization", BASIC).GET());
            assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).as(path).contains("no-store");
        }
        assertThat(get("/console/desk.html").headers().firstValue("Cache-Control").orElseThrow()).as("the way to the sign-in page").contains("no-store");
    }

    /** The list of public files is written out here on purpose: opening another one has to be done in two places. */
    @Test
    void theHomepageNeedsNoLoginAndNothingElseBecamePublic() throws Exception {
        Set<String> open = Set.of("/home/sign-up.html", "/home/sign-up.js", "/home/card.css", "/home/call.js", "/home/index.html", "/home/home.css", "/home/home.js", "/home/flow.js",
                "/home/entry.css", "/home/flower.js", "/home/api.css", "/console/login.html", "/console/login.js",
                "/console/common.js", "/console/schibsted-grotesk.woff2", "/console/schibsted-grotesk-OFL.txt");
        assertThat(get("/").statusCode()).isEqualTo(200);
        Resource[] files = new PathMatchingResourcePatternResolver().getResources("classpath:/static/**/*.*");
        Set<String> served = new TreeSet<>();
        for (Resource file : files) {
            String path = file.getURL().getPath().replaceFirst(".*/static/", "/");
            if (get(path).statusCode() == 200) {
                served.add(path);
            }
        }
        assertThat(files).as("the files were found").hasSizeGreaterThan(open.size());
        assertThat(served).containsExactlyInAnyOrderElementsOf(open);
        assertThat(get("/home/added-later.js").statusCode()).as("a file nobody has decided about").isEqualTo(401);
        assertThat(send(request("/").POST(HttpRequest.BodyPublishers.noBody())).statusCode()).as("only for reading").isEqualTo(403);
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
                "/sim/banks/SIMA/accounts/B-100", "/session",
                "/actuator/prometheus"}) {
            assertThat(send(request(path).header("X-Requested-With", "fetch").GET()).statusCode())
                    .as(path).isEqualTo(401);
        }
    }

    /** The repository is public, and so is what the API does. Doing it still needs the login. */
    @Test
    void everyoneMayReadTheDescriptionOfTheApi() throws Exception {
        assertThat(get("/v3/api-docs").body()).contains("\"/payments\"");
        assertThat(get("/swagger-ui.html").headers().firstValue("Location")).get().asString().endsWith("/swagger-ui/index.html");
        assertThat(get("/swagger-ui/index.html").body()).contains("<title>API · Settle</title>", "class=\"settle-header\"");
        assertThat(send(request("/v3/api-docs").POST(HttpRequest.BodyPublishers.noBody())).statusCode()).as("only for reading").isEqualTo(403);
    }

    /** A browser gets something to read, a program something to parse. */
    @Test
    void wrongAddressesAreAnsweredInTheLanguageOfWhoAsks() throws Exception {
        HttpResponse<String> page = send(request("/nowhere").header("Authorization", BASIC).header("Accept", "text/html,*/*;q=0.8").GET());
        assertThat(page.statusCode()).isEqualTo(404);
        assertThat(page.headers().firstValue("Content-Type")).get().asString().startsWith("text/html");
        assertThat(page.body()).contains("There is no such page.");
        HttpResponse<String> problem = send(request("/nowhere").header("Authorization", BASIC).GET());
        assertThat(problem.statusCode()).isEqualTo(404);
        assertThat(problem.body()).contains("https://settle.dev/problems/not-found");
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

    /** R-17. The record of who did something must not be whatever the caller typed. */
    @Test
    void whoActedIsTakenFromTheLogin() throws Exception {
        long difference = openDifference();
        String path = "/ops/reconciliation-exceptions/" + difference + "/resolution";

        HttpResponse<String> asSomeoneElse = postAsOperator(path, "{\"operator\":\"thandi\",\"reason\":\"called\"}");
        assertThat(asSomeoneElse.statusCode()).isEqualTo(400);
        assertThat(asSomeoneElse.body()).contains("operator is taken from the login");

        HttpResponse<String> done = postAsOperator(path, "{\"reason\":\"called\"}");
        assertThat(done.statusCode()).as(done.body()).isEqualTo(200);
        assertThat(done.body()).contains("\"resolvedBy\":\"operator\"");
        assertThat(jdbc.sql("SELECT operator FROM reconciliation_resolution WHERE item_id = ?").param(difference)
                .query(String.class).single()).isEqualTo("operator");
    }

    /** R-17. Thirty guesses in two seconds, and then the right one, used to work. */
    @Test
    void guessingIsSlowedDownAndTheRightPasswordWorksAgainAfterThePause() throws Exception {
        assertThat(basic("correct horse battery").statusCode()).as("forgets the failures of other tests").isEqualTo(200);
        for (int i = 0; i < LoginThrottle.FREE_ATTEMPTS; i++) {
            assertThat(basic("guess " + i).statusCode()).isEqualTo(401);
        }
        HttpResponse<String> refused = basic("correct horse battery");
        assertThat(refused.statusCode()).as("not even looked at").isEqualTo(429);
        assertThat(refused.headers().firstValue("Retry-After")).hasValue("1");
        assertThat(refused.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/problem+json");
        assertThat(attemptToSignIn("correct horse battery").statusCode()).as("the form as well").isEqualTo(429);
        assertThat(get("/actuator/health").statusCode()).as("nothing else is refused").isEqualTo(200);

        clock.advance(Duration.ofSeconds(2));
        assertThat(basic("correct horse battery").statusCode()).isEqualTo(200);
        assertThat(basic("guess").statusCode()).as("counted from the start again").isEqualTo(401);
        assertThat(basic("correct horse battery").statusCode()).isEqualTo(200);
    }

    @Test
    void guessesSentAtTheSameMomentAreNotAllLookedAt() throws Exception {
        List<Integer> answers = atOnce(30, i -> basic("guess " + i));
        assertThat(answers).containsOnly(401, 429);
        assertThat(answers.stream().filter(status -> status == 401)).hasSize(LoginThrottle.FREE_ATTEMPTS);
        clock.advance(Duration.ofMinutes(2));
        assertThat(basic("correct horse battery").statusCode()).isEqualTo(200);
    }

    @Test
    void aScriptCanSendManyRequestsWithTheRightPasswordAtOnce() throws Exception {
        assertThat(atOnce(30, i -> basic("correct horse battery"))).containsOnly(200);
    }

    private interface Call {
        HttpResponse<String> send(int number) throws Exception;
    }

    private static List<Integer> atOnce(int times, Call call) throws Exception {
        try (var clients = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Callable<Integer>> calls = java.util.stream.IntStream.range(0, times)
                    .<java.util.concurrent.Callable<Integer>>mapToObj(i -> () -> call.send(i).statusCode()).toList();
            List<Integer> answers = new java.util.ArrayList<>();
            for (var answer : clients.invokeAll(calls)) {
                answers.add(answer.get());
            }
            return answers;
        }
    }

    @AfterEach
    void resetClock() {
        clock.reset();
    }

    private HttpResponse<String> basic(String password) throws Exception {
        String login = Base64.getEncoder().encodeToString(("operator:" + password).getBytes(StandardCharsets.UTF_8));
        return send(request("/ops/dead-letters").header("Authorization", "Basic " + login).GET());
    }

    private HttpResponse<String> postAsOperator(String path, String body) throws Exception {
        return send(request(path).header("Authorization", BASIC).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    /** A line about an unknown payment on the statement of a cycle in which nothing cleared. */
    /** In a currency of its own, because it stays in the shared database and other tests plant cycles in XTS. */
    private long openDifference() {
        return jdbc.sql("""
                WITH bank AS (INSERT INTO participant (code, name, base_url) VALUES (:bank, 'Bank', 'http://localhost:1') RETURNING code),
                     cycle AS (INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at, status, settled_at)
                               VALUES ('NOK', DATE '2020-01-01', TIMESTAMPTZ '2020-01-01 00:00Z', TIMESTAMPTZ '2020-01-02 00:00Z', 'SETTLED', now())
                               RETURNING id),
                     statement AS (INSERT INTO participant_statement (statement_id, participant_code, cycle_id, entry_count, total_amount, payload)
                                   SELECT 'S-1', bank.code, cycle.id, 1, 100, '{}' FROM bank, cycle RETURNING id),
                     line AS (INSERT INTO statement_line (statement_id, line_number, entry_reference, amount, booked_at)
                              SELECT id, 1, 'E-1', 100, now() FROM statement RETURNING id, statement_id)
                INSERT INTO reconciliation_item (statement_id, statement_line_id, result, reason)
                SELECT statement_id, id, 'UNKNOWN_PAYMENT', 'x' FROM line RETURNING id
                """).param("bank", "LOG" + ThreadLocalRandom.current().nextInt(1_000_000)).query(Long.class).single();
    }

    private HttpResponse<String> signIn(String password) throws Exception {
        HttpResponse<String> response = attemptToSignIn(password);
        assertThat(response.statusCode()).isEqualTo(302);
        return response;
    }

    private HttpResponse<String> attemptToSignIn(String password) throws Exception {
        get("/console/login.html"); // sets the XSRF-TOKEN cookie
        String form = "username=operator&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        return send(request("/login")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-XSRF-TOKEN", csrfCookie())
                .POST(HttpRequest.BodyPublishers.ofString(form)));
    }

    private HttpResponse<String> postReport(String body, String token) throws Exception {
        HttpRequest.Builder request = request("/participants/SIMA/status-reports")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header(ParticipantTokens.HEADER, token);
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
