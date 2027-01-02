package dev.settle.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.IntegrationTest;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** What a visitor without an account may do, and above all what not. */
@IntegrationTest
@TestPropertySource(properties = {
        "settle.http.limits.enabled=false", // all its requests come from one address; RequestLimitTest is about them
        "settle.security.enabled=true",
        "settle.security.operator-username=operator",
        "settle.security.operator-password=correct horse battery",
        "settle.security.participant-token=bank-secret",
        "settle.security.guest.enabled=true",
        "settle.security.guest.max-sessions=3"})
class GuestAccessTest {

    static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString("operator:correct horse battery".getBytes(StandardCharsets.UTF_8));

    /** Written out here on purpose: opening something else to guests has to be done in two places. */
    static final Set<String> READABLE = Set.of("/", "/session", "/ops/overview", "/ops/banks", "/ops/banks/{code}/messages", "/ops/desk", "/ops/payments/{id}/history",
            "/ops/incoming-payments", "/ops/incoming-payments/{id}", "/ops/ledger-entries/{id}", "/ops/settlement-cycles", "/ops/settlement-cycles/{id}",
            "/ops/reconciliation-exceptions", "/ops/refused-statements", "/sim/banks", "/sim/lab", "/sim/lab/runs/{paymentId}/books",
            "/payments", "/accounts", "/accounts/{id}", "/accounts/{id}/statement");
    static final Set<String> MAY_DO = Set.of("/sim/lab/runs", "/sim/accounts", "/sim/accounts/{id}/deposits", "/payments");
    /** These do not ask who is signed in. Banks have a token instead. */
    static final Set<String> OPEN_TO_ALL = Set.of("/login/options", "/login/guest", "/sign-up", "/error", "/swagger-ui.html",
            "/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/swagger-config", "/participants/{code}/status-reports",
            "/participants/{code}/instructions", "/participants/{code}/instructions/{messageId}");

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ParticipantRegistry participants;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping endpoints;

    CookieManager cookies;
    HttpClient browser;

    @BeforeEach
    void newBrowserAndNoGuests() {
        cookies = new CookieManager();
        browser = HttpClient.newBuilder().cookieHandler(cookies).followRedirects(HttpClient.Redirect.NEVER).build();
        jdbc.sql("DELETE FROM spring_session").update();
    }

    @Test
    void aGuestIsNotTheOperatorAndSettleSaysSo() throws Exception {
        assertThat(get("/session").statusCode()).as("nobody yet").isEqualTo(401);
        assertThat(get("/login/options").body()).isEqualTo("{\"guest\":true,\"login\":true,\"signUp\":true}");

        assertThat(enter().statusCode()).isEqualTo(204);

        assertThat(get("/session").body()).isEqualTo("{\"loginRequired\":true,\"user\":\"guest\",\"guest\":true,\"customer\":false}");
        assertThat(asOperator("/session").body()).contains("\"user\":\"operator\"", "\"guest\":false");
        for (String page : List.of("overview", "desk", "incoming", "settlement", "banks", "lab")) {
            assertThat(get("/console/" + page + ".html").statusCode()).as(page).isEqualTo(200);
        }
    }

    /** Goes through every endpoint there is, so that a new one is closed until somebody decides otherwise. */
    @Test
    void aGuestUsesWhatTheConsoleOffersAndNothingElse() throws Exception {
        enter();
        Set<String> let = new TreeSet<>();
        List<String> asked = new ArrayList<>();
        for (var mapping : endpoints.getHandlerMethods().keySet()) {
            Set<RequestMethod> methods = mapping.getMethodsCondition().getMethods();
            for (String pattern : mapping.getPatternValues()) {
                if (OPEN_TO_ALL.contains(pattern)) {
                    continue;
                }
                assertThat(methods).as(pattern + " names its methods").isNotEmpty();
                for (RequestMethod method : methods) {
                    String path = pattern.contains("/payments/") || pattern.contains("/incoming-payments/") ? pattern.replace("{id}", UUID.randomUUID().toString()).replaceAll("\\{[a-zA-Z]+}", "1")
                            : pattern.replaceAll("\\{[a-zA-Z]+}", "1");
                    int status = send(method.name(), path, "{}").statusCode();
                    asked.add(method + " " + pattern);
                    if (status != 403) {
                        let.add(method + " " + pattern);
                    }
                }
            }
        }
        assertThat(asked).as("the endpoints were found").contains("POST /payments", "GET /accounts/{id}", "POST /ops/incoming-payments/{id}/return",
                "POST /ops/payments/{id}/resolution", "POST /ops/dead-letters/{eventId}/retry").hasSizeGreaterThan(20);
        assertThat(let).containsExactlyInAnyOrderElementsOf(Stream.concat(
                READABLE.stream().map(path -> "GET " + path), MAY_DO.stream().map(path -> "POST " + path)).toList());
        for (String other : List.of("/actuator/prometheus", "/actuator/metrics")) {
            assertThat(get(other).statusCode()).as(other).isEqualTo(403);
        }
    }

    /** A guest has accounts to try payments with. Those of everyone else do not exist for a guest. */
    @Test
    void aGuestPaysFromTheirOwnAccountsAndNoOthers() throws Exception {
        String unique = Integer.toString(ThreadLocalRandom.current().nextInt(100_000, 1_000_000));
        String bank = "GPB" + unique;
        participants.upsert(bank, "Bank", "http://localhost:1");
        String someone = account("Zanele-" + unique);
        send("POST", "/sim/accounts/" + someone + "/deposits", "{\"amount\":\"50.00\"}", BASIC);
        String theirs = pay(someone, "\"payeeAccountId\":" + account("Bongani-" + unique) + ",\"reference\":\"rent " + unique + "\"");

        enter();
        assertThat(get("/accounts").body()).isEqualTo("{\"items\":[],\"next\":null}");
        String mine = field(send("POST", "/sim/accounts", "{\"name\":\"Mine-" + unique + "\",\"currency\":\"ZAR\"}"), "\"id\":(\\d+)");
        String other = field(send("POST", "/sim/accounts", "{\"name\":\"Other-" + unique + "\",\"currency\":\"ZAR\"}"), "\"id\":(\\d+)");
        assertThat(send("POST", "/sim/accounts/" + mine + "/deposits", "{\"amount\":\"100.00\"}").statusCode()).isEqualTo(204);
        assertThat(send("POST", "/sim/accounts/" + mine + "/deposits", "{\"amount\":\"10000.01\"}").statusCode()).as("too much").isEqualTo(422);
        assertThat(send("POST", "/sim/accounts", "{\"currency\":\"ZAR\",\"overdraftLimit\":\"5.00\"}").statusCode()).as("an overdraft").isEqualTo(422);
        String body = "{\"payerAccountId\":%s,%s,\"amount\":\"1.00\",\"currency\":\"ZAR\",\"reference\":\"lunch " + unique + "\"}";
        assertThat(send("POST", "/payments", body.formatted(mine, "\"payeeAccountId\":" + other)).statusCode()).isEqualTo(201);
        assertThat(send("POST", "/payments", body.formatted(mine, "\"beneficiary\":{\"bankCode\":\"" + bank + "\",\"accountNumber\":\"B-1\"}")).statusCode()).isEqualTo(202);

        // Somebody else's account, as payer, as payee, and to look at: always as if it did not exist.
        HttpResponse<String> stolen = send("POST", "/payments", body.formatted(someone, "\"payeeAccountId\":" + mine));
        HttpResponse<String> absent = send("POST", "/payments", body.formatted("999999999", "\"payeeAccountId\":" + mine));
        assertThat(stolen.statusCode()).isEqualTo(422);
        assertThat(stolen.body().replace(someone, "")).isEqualTo(absent.body().replace("999999999", ""));
        assertThat(send("POST", "/payments", body.formatted(mine, "\"payeeAccountId\":" + someone)).statusCode()).isEqualTo(422);
        assertThat(get("/accounts/" + someone).statusCode()).isEqualTo(404);
        assertThat(get("/accounts/" + someone + "/statement").statusCode()).isEqualTo(404);
        assertThat(send("POST", "/sim/accounts/" + someone + "/deposits", "{\"amount\":\"1.00\"}").statusCode()).isEqualTo(404);
        assertThat(asOperator("/accounts/" + someone).body()).contains("\"balance\":\"40.00\"");

        assertThat(get("/accounts").body()).contains("Mine-" + unique, "Other-" + unique).doesNotContain("Zanele");
        assertThat(get("/accounts/" + mine + "/statement").body()).contains("\"balanceAfter\":\"98.00\"", "lunch " + unique);
        // The list has everybody's payments, and names only in the guest's own.
        String list = get("/payments?limit=100").body();
        assertThat(list).contains(theirs, "\"payer\":\"A customer\"", "Mine-" + unique).doesNotContain("Zanele", "Bongani", "rent " + unique);
        assertThat(get("/payments?reference=rent").body()).as("a search says nothing about others").doesNotContain(theirs);
        assertThat(get("/payments?payerAccountId=" + someone).body()).contains("\"items\":[]");
        assertThat(get("/payments?accountId=" + someone).body()).contains("\"items\":[]");
        assertThat(get("/payments?reference=lunch").body()).contains("Mine-" + unique);

        // Another guest starts with nothing.
        enter();
        assertThat(get("/accounts/" + mine).statusCode()).isEqualTo(404);
        assertThat(send("POST", "/payments", body.formatted(mine, "\"payeeAccountId\":" + other)).statusCode()).isEqualTo(422);
    }

    @Test
    void aGuestOpensOnlySoManyAccounts() throws Exception {
        enter();
        for (int i = 0; i < 10; i++) {
            assertThat(send("POST", "/sim/accounts", "{\"currency\":\"ZAR\"}").statusCode()).isEqualTo(201);
        }
        assertThat(send("POST", "/sim/accounts", "{\"currency\":\"ZAR\"}").statusCode()).isEqualTo(422);
    }

    /** Everyone's payments to the bank would wait for it. */
    @Test
    void aGuestBreaksOnePaymentButNotABank() throws Exception {
        String bank = "GCB" + ThreadLocalRandom.current().nextInt(100_000, 1_000_000);
        participants.upsert(bank, "Bank", "http://localhost:1");
        enter();

        assertThat(get("/sim/lab?bank=" + bank).body()).contains("Only an operator can stop a bank");
        HttpResponse<String> crash = send("POST", "/sim/lab/runs", "{\"bank\":\"%s\",\"scenario\":\"CRASH_BANK\"}".formatted(bank));
        assertThat(crash.statusCode()).as(crash.body()).isIn(409, 503);
        assertThat(send("PUT", "/sim/banks/" + bank + "/scenario", "{\"scenario\":\"CRASH_BANK\"}").statusCode()).isEqualTo(403);
    }

    @Test
    void aGuestSeesTheMoneyButNotThePeople() throws Exception {
        String unique = Integer.toString(ThreadLocalRandom.current().nextInt(100_000, 1_000_000));
        String bank = "GST" + unique;
        participants.upsert(bank, "Bank", "http://localhost:1");
        String payer = account("Zanele-" + unique);
        send("POST", "/sim/accounts/" + payer + "/deposits", "{\"amount\":\"50.00\"}", BASIC);
        String here = pay(payer, "\"payeeAccountId\":" + account("Bongani-" + unique));
        String elsewhere = pay(payer, "\"beneficiary\":{\"bankCode\":\"%s\",\"accountNumber\":\"ACC-%s\",\"name\":\"Lerato\"}".formatted(bank, unique));
        jdbc.sql("INSERT INTO operator_action (action, payment_id, operator, reason) VALUES ('RETRY_DELIVERY', :id::uuid, :who, :why)")
                .param("id", elsewhere).param("who", "naledi-" + unique).param("why", "Zanele called, " + unique).update();
        jdbc.sql("""
                INSERT INTO inbound_message (message_id, participant_code, message_type, payload, payment_id, outcome, detail, conflict_kind, reported_status)
                VALUES (:message, :bank, 'x', '{}', :id::uuid, 'CONFLICT', :detail, 'OUTCOME', 'RJCT')
                """).param("message", "MSG-" + unique).param("bank", bank).param("id", elsewhere)
                .param("detail", "account of Lerato " + unique).update();
        long cycle = unusableStatementAndDifferences(bank, unique);
        long entry = jdbc.sql("SELECT id FROM journal_entry WHERE reference = ?").param("payment:" + here).query(Long.class).single();

        String incoming = incoming(bank, unique);

        enter();
        for (String path : List.of("/ops/incoming-payments", "/ops/incoming-payments/" + incoming, "/ops/desk", "/ops/payments/" + here + "/history", "/ops/payments/" + elsewhere + "/history",
                "/ops/ledger-entries/" + entry, "/ops/reconciliation-exceptions?includeResolved=true&cycleId=" + cycle, "/ops/refused-statements")) {
            assertThat(asOperator(path).body().replace(bank, "")).as("an operator sees it at " + path).contains(unique);
            HttpResponse<String> shown = get(path);
            assertThat(shown.statusCode()).as(path).isEqualTo(200);
            // Payment and message ids are random, so the bank's code is the only place for these digits.
            assertThat(shown.body().replace(bank, "")).as(path).doesNotContain(unique, "Zanele", "Bongani", "Lerato", "naledi");
        }
        assertThat(get("/ops/payments/" + here + "/history").body())
                .contains("\"payer\":\"A customer\"", "\"payee\":\"A customer\"", "\"account\":\"A customer\"", "\"amount\":\"10.00\"");
        assertThat(get("/ops/payments/" + elsewhere + "/history").body())
                .contains("\"payee\":\"a customer of " + bank + "\"", "\"operator\":\"an operator\"", "Payments in transit ZAR");
    }

    /** A payment from the bank in which everything a bank can write names somebody. Returns its id. */
    private String incoming(String bank, String unique) throws Exception {
        String code = jdbc.sql("SELECT code FROM account WHERE name = ?").param("Bongani-" + unique).query(String.class).single();
        HttpResponse<String> answer = browser.send(request("/participants/" + bank + "/instructions")
                .header("Settle-Participant-Token", "bank-secret").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                {"messageId":"MSG-IN-%1$s","endToEndId":"for Bongani %1$s","amount":"3.00","currency":"ZAR","debtorName":"Lerato %1$s",
                 "debtorAccount":"ACC-%1$s","debtorAgent":"%2$s","creditorName":"Bongani","creditorAccount":"%3$s","creditorAgent":"SETTLE",
                 "remittanceInformation":"from Lerato %1$s"}""".formatted(unique, bank, code))).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(answer.body()).contains("ACSC");
        return jdbc.sql("SELECT id::text FROM incoming_payment WHERE participant_code = ?").param(bank).query(String.class).single();
    }

    @Test
    void aGuestSessionNeedsTheCsrfTokenAndIsAlwaysANewOne() throws Exception {
        get("/console/login.html");
        assertThat(browser.send(request("/login/guest").POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode()).as("without the token").isEqualTo(403);

        enter();
        String first = session();
        enter();
        assertThat(session()).isNotEqualTo(first);
        assertThat(jdbc.sql("SELECT max_inactive_interval FROM spring_session WHERE principal_name = 'guest'").query(Integer.class).list())
                .as("the first one is gone, and a guest's session is short").containsExactly(900);
    }

    @Test
    void aGuestWhoSignsInGetsAnOperatorsSession() throws Exception {
        enter();
        String asGuest = session();

        HttpResponse<String> signedIn = browser.send(request("/login").header("X-XSRF-TOKEN", token())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=operator&password=correct+horse+battery")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(signedIn.headers().firstValue("Location").orElseThrow()).doesNotContain("error");
        assertThat(session()).isNotEqualTo(asGuest);
        assertThat(get("/session").body()).contains("\"user\":\"operator\"", "\"guest\":false");
        assertThat(get("/ops/dead-letters").statusCode()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT principal_name, max_inactive_interval FROM spring_session").query().listOfRows())
                .singleElement().satisfies(row -> assertThat(row).containsEntry("max_inactive_interval", 1800).containsEntry("principal_name", "operator"));
    }

    @Test
    void thereIsRoomForSoManyGuestsAndOperatorsAlwaysGetIn() throws Exception {
        for (int i = 0; i < 3; i++) {
            cookies.getCookieStore().removeAll();
            assertThat(enter().statusCode()).isEqualTo(204);
        }
        cookies.getCookieStore().removeAll();
        HttpResponse<String> full = enter();
        assertThat(full.statusCode()).isEqualTo(429);
        assertThat(full.headers().firstValue("Retry-After")).hasValue("60");
        assertThat(asOperator("/ops/desk").statusCode()).isEqualTo(200);

        jdbc.sql("UPDATE spring_session SET expiry_time = 0").update();
        assertThat(enter().statusCode()).as("the others have left").isEqualTo(204);
    }

    /** In a currency with three decimals, which {@code unusedCurrency()} never gives to another test. */
    private long unusableStatementAndDifferences(String bank, String unique) {
        long cycle = jdbc.sql("""
                INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at, status, settled_at)
                VALUES ('OMR', DATE '2020-01-01', TIMESTAMPTZ '2020-01-01 00:00Z', TIMESTAMPTZ '2020-01-02 00:00Z', 'SETTLED', now()) RETURNING id
                """).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO refused_statement (cycle_id, participant_code, kind, reason, answer_start, answer_length)
                VALUES (?, ?, 'INVALID', ?, ?, 10)""").params(cycle, bank, "no account " + unique, "{\"account\":" + unique + "}").update();
        String other = bank + "X";
        participants.upsert(other, "Bank", "http://localhost:1");
        jdbc.sql("""
                WITH statement AS (INSERT INTO participant_statement (statement_id, participant_code, cycle_id, entry_count, total_amount, payload)
                                   VALUES ('S-1', :bank, :cycle, 1, 100, '{}') RETURNING id),
                     line AS (INSERT INTO statement_line (statement_id, line_number, entry_reference, amount, booked_at)
                              SELECT id, 1, :reference, 100, now() FROM statement RETURNING id, statement_id),
                     item AS (INSERT INTO reconciliation_item (statement_id, statement_line_id, result, reason)
                              SELECT statement_id, id, 'UNKNOWN_PAYMENT', :reason FROM line RETURNING id)
                INSERT INTO reconciliation_resolution (item_id, operator, reason) SELECT id, :operator, :reason FROM item
                """).param("bank", other).param("cycle", cycle).param("reference", "REF-" + unique)
                .param("reason", "paid to Lerato " + unique).param("operator", "naledi-" + unique).update();
        return cycle;
    }

    private String account(String name) throws Exception {
        return field(send("POST", "/sim/accounts", "{\"name\":\"" + name + "\",\"currency\":\"ZAR\"}", BASIC), "\"id\":(\\d+)");
    }

    private String pay(String payer, String to) throws Exception {
        return field(send("POST", "/payments", "{\"payerAccountId\":%s,%s,\"amount\":\"10.00\",\"currency\":\"ZAR\"}".formatted(payer, to), BASIC),
                "\"id\":\"([^\"]+)\"");
    }

    private static String field(HttpResponse<String> response, String pattern) {
        var match = java.util.regex.Pattern.compile(pattern).matcher(response.body());
        assertThat(match.find()).as(response.body()).isTrue();
        return match.group(1);
    }

    private HttpResponse<String> enter() throws Exception {
        get("/console/login.html"); // sets the XSRF-TOKEN cookie
        return send("POST", "/login/guest", "");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return send("GET", path, null);
    }

    private HttpResponse<String> asOperator(String path) throws Exception {
        return HttpClient.newHttpClient().send(request(path).header("Authorization", BASIC).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        return send(method, path, body, null);
    }

    private HttpResponse<String> send(String method, String path, String body, String authorization) throws Exception {
        HttpRequest.Builder request = request(path).header("X-XSRF-TOKEN", token()).header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return browser.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("X-Requested-With", "fetch");
    }

    private String token() {
        return cookie("XSRF-TOKEN");
    }

    private String session() {
        return cookie("SESSION");
    }

    private String cookie(String name) {
        return cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals(name))
                .map(HttpCookie::getValue).findFirst().orElse("");
    }
}
