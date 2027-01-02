package dev.settle.core.customers;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.ledger.Ledger;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.IntegrationTest;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** ADR-0031: signing up, what a customer may do and above all what not, and being forgotten. */
@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
        "settle.http.limits.enabled=false", // all its requests come from one address; RequestLimitTest is about them
        "settle.security.enabled=true",
        "settle.security.operator-username=operator",
        "settle.security.operator-password=correct horse battery",
        "settle.security.participant-token=bank-secret",
        "settle.security.guest.enabled=true",
        "settle.sign-up.per-hour-and-address=1000",
        "settle.sign-up.per-day=100000",
        "settle.sign-up.payments-per-day=4"})
class CustomerAccountsTest {

    static final String PASSWORD = "a short sentence works well";

    /** These do not ask who is signed in. Written out on purpose, as in GuestAccessTest. */
    static final Set<String> OPEN_TO_ALL = Set.of("/", "/login/options", "/login/guest", "/sign-up", "/error", "/swagger-ui.html",
            "/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/swagger-config", "/participants/{code}/status-reports",
            "/participants/{code}/instructions", "/participants/{code}/instructions/{messageId}");

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    Ledger ledger;

    @Autowired
    ParticipantRegistry participants;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping endpoints;

    String unique;
    String email;
    Visitor visitor;

    @BeforeEach
    void somebodyNew() {
        unique = UUID.randomUUID().toString().substring(0, 8);
        email = "Thandi." + unique + "@example.com";
        visitor = new Visitor(port);
    }

    /** All tests share one address, and wrong passwords of several would add up to a pause. A right one ends the count. */
    @AfterEach
    void forgetFailedLogins() throws Exception {
        assertThat(new Visitor(port).logIn("operator", "correct horse battery")).isEqualTo("/console/overview.html");
    }

    @Test
    void somebodyNewSignsUpLogsInAndHasR1000() throws Exception {
        assertThat(visitor.signUp("  Thandi ", email, PASSWORD).statusCode()).isEqualTo(204);
        assertThat(visitor.get("/me").statusCode()).as("signing up is not logging in").isEqualTo(401);

        assertThat(visitor.logIn(email.toLowerCase() + " ", PASSWORD)).as("upper and lower case do not matter").isEqualTo("/account/index.html");

        assertThat(visitor.get("/me").body()).contains("\"firstName\":\"Thandi\"", "\"balance\":\"1000.00\"", "\"currency\":\"ZAR\"", "\"accountNumber\":\"CUST-");
        assertThat(visitor.get("/me/payments").body()).contains("\"direction\":\"OPENING\"", "\"amount\":\"1000.00\"");
        assertThat(visitor.get("/account/index.html").statusCode()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT password_hash FROM customer WHERE email = ?").param(email).query(String.class).single())
                .startsWith("{bcrypt}$2").doesNotContain(PASSWORD);
    }

    @Test
    void aFormThatCannotBeUsedSaysWhy() throws Exception {
        assertThat(visitor.signUp("", email, PASSWORD).body()).contains("\"field\":\"firstName\"");
        assertThat(visitor.signUp("x".repeat(25), email, PASSWORD).body()).contains("\"field\":\"firstName\"");
        assertThat(visitor.signUp("Thandi", "thandi", PASSWORD).body()).contains("\"field\":\"email\"");
        assertThat(visitor.signUp("Thandi", "a\\u0000b@example.com", PASSWORD).body()).contains("email must not contain control characters");
        assertThat(visitor.signUp("Thandi", email, "eleven char").body()).contains("\"field\":\"password\"", "12 characters");
        assertThat(visitor.signUp("Thandi", email, "é".repeat(37)).body()).as("74 bytes").contains("\"field\":\"password\"");
        HttpResponse<String> own = visitor.signUp("Thandi", email, email);
        assertThat(own.statusCode()).isEqualTo(422);
        assertThat(own.body()).contains("\"field\":\"password\"");
        assertThat(customers()).isZero();
    }

    @Test
    void theFormSentTwiceMakesOneCustomerAndOneCredit() throws Exception {
        HttpResponse<String> first = visitor.signUp("Thandi", email, PASSWORD);
        String account = accountOf(email);
        HttpResponse<String> again = new Visitor(port).signUp("Somebody", email.toUpperCase(), "another long password");

        assertThat(again.statusCode()).as("nobody learns that the email is known").isEqualTo(first.statusCode()).isEqualTo(204);
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(again.headers().map().keySet()).as("nor from the headers").isSubsetOf(first.headers().map().keySet());
        assertThat(customers()).isEqualTo(1);
        assertThat(accountOf(email)).isEqualTo(account);
        assertThat(credits(account)).isEqualTo(1);
        assertThat(visitor.logIn(email, "another long password")).as("and it changes nothing").contains("error");
        assertThat(visitor.logIn(email, PASSWORD)).isEqualTo("/account/index.html");
    }

    @Test
    void theFormSentTwentyTimesAtOnceMakesOneCustomerAndOneCredit() throws Exception {
        long accounts = accounts();
        long given = given();
        List<Callable<Integer>> clicks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Visitor each = new Visitor(port);
            each.get("/home/sign-up.html");
            clicks.add(() -> each.signUp("Thandi", email, PASSWORD).statusCode());
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            for (Future<Integer> answer : pool.invokeAll(clicks)) {
                assertThat(answer.get()).isEqualTo(204);
            }
        }
        assertThat(customers()).isEqualTo(1);
        assertThat(accounts()).as("no account without an owner").isEqualTo(accounts + 1);
        assertThat(given()).isEqualTo(given + 1);
        assertThat(credits(accountOf(email))).isEqualTo(1);
    }

    /** Goes through every endpoint there is, so that a new one is closed until somebody decides otherwise. */
    @Test
    void aCustomerHasTheirOwnAccountAndWhatEveryGuestHasAndNothingElse() throws Exception {
        customer();
        Set<String> let = new TreeSet<>();
        List<String> asked = new ArrayList<>();
        for (var mapping : endpoints.getHandlerMethods().keySet()) {
            for (String pattern : mapping.getPatternValues()) {
                if (OPEN_TO_ALL.contains(pattern)) {
                    continue;
                }
                for (RequestMethod method : mapping.getMethodsCondition().getMethods()) {
                    String path = pattern.replace("{id}", pattern.contains("payments/") ? UUID.randomUUID().toString() : "1").replaceAll("\\{[a-zA-Z]+}", "1");
                    asked.add(method + " " + pattern);
                    if (visitor.send(method.name(), path, "{}", "key").statusCode() != 403) {
                        let.add(method + " " + pattern);
                    }
                }
            }
        }
        assertThat(asked).contains("POST /payments", "GET /accounts/{id}", "GET /session", "GET /ops/desk", "POST /sim/accounts",
                "POST /ops/payments/{id}/resolution").hasSizeGreaterThan(20);
        assertThat(let.stream().filter(request -> request.contains(" /me"))).containsExactly("GET /me", "GET /me/payments", "GET /me/payments/{id}",
                "GET /me/statement", "POST /me/deletion", "POST /me/password", "POST /me/payments");
        // The rest is what GuestAccessTest allows a guest, one by one. This only compares the two.
        Visitor guest = new Visitor(port);
        guest.get("/console/login.html");
        guest.post("/login/guest", "");
        for (String request : asked) {
            String[] parts = request.split(" ");
            if (!parts[1].startsWith("/me")) {
                String path = parts[1].replace("{id}", parts[1].contains("payments/") ? UUID.randomUUID().toString() : "1").replaceAll("\\{[a-zA-Z]+}", "1");
                assertThat(let.contains(request)).as(request).isEqualTo(guest.send(parts[0], path, "{}", "key").statusCode() != 403);
            }
        }
        assertThat(let).doesNotContain("POST /ops/payments/{id}/resolution", "POST /ops/incoming-payments/{id}/return", "PUT /sim/banks/{code}/scenario");
        for (String other : List.of("/actuator/prometheus", "/actuator/metrics")) {
            assertThat(visitor.get(other).statusCode()).as(other).isEqualTo(403);
        }
        assertThat(visitor.get("/session").body()).contains("\"guest\":true", "\"customer\":true");
    }

    /** In the console a customer sees what a guest sees: that there are others, and not who. */
    @Test
    void theConsoleTellsACustomerNothingAboutOthers() throws Exception {
        String thandi = customer();
        visitor.post("/me/payments", "{\"bank\":\"%s\",\"accountNumber\":\"B-100\",\"amount\":\"12.34\",\"note\":\"for %s\"}".formatted(bank(), unique));
        long account = ledger.accountByCode(thandi).orElseThrow().id().value();
        Visitor bongani = new Visitor(port);
        bongani.signUp("Bongani", "b." + email, PASSWORD);
        bongani.logIn("b." + email, PASSWORD);

        assertThat(bongani.get("/console/payments.html").statusCode()).isEqualTo(200);
        assertThat(bongani.get("/payments?limit=100").body()).contains("12.34", "A customer").doesNotContain(thandi, unique);
        assertThat(bongani.get("/accounts/" + account).statusCode()).isEqualTo(404);
        assertThat(bongani.get("/accounts/" + account + "/statement").statusCode()).isEqualTo(404);
        assertThat(bongani.get("/accounts?search=" + thandi).body()).contains("\"items\":[]");
        String operatorsView = operator("/payments?limit=100");
        assertThat(operatorsView).contains(thandi).as("nor does an operator see the note").doesNotContain("for " + unique);
    }

    @Test
    void onesOwnPaymentsCanBeFoundAndReadInFull() throws Exception {
        String mine = customer();
        Visitor bongani = new Visitor(port);
        bongani.signUp("Bongani", "b." + email, PASSWORD);
        bongani.logIn("b." + email, PASSWORD);
        String his = accountOf("b." + email);
        String bank = bank();
        visitor.post("/me/payments", "{\"accountNumber\":\"%s\",\"amount\":\"20\",\"note\":\"  Lunch 100%% \"}".formatted(his));
        visitor.post("/me/payments", "{\"bank\":\"%s\",\"accountNumber\":\"B-100\",\"amount\":\"30\"}".formatted(bank));
        visitor.post("/me/payments", "{\"accountNumber\":\"%s\",\"amount\":\"5000\"}".formatted(his));

        assertThat(amounts(visitor, "")).containsExactly("5000.00", "30.00", "20.00", "1000.00");
        assertThat(amounts(visitor, "?show=OUT")).containsExactly("5000.00", "30.00", "20.00");
        assertThat(amounts(visitor, "?show=IN")).containsExactly("1000.00");
        assertThat(amounts(visitor, "?show=ON_ITS_WAY")).containsExactly("30.00");
        assertThat(amounts(visitor, "?show=FAILED")).containsExactly("5000.00");
        assertThat(amounts(visitor, "?search=lunch%20100%25")).containsExactly("20.00");
        assertThat(amounts(visitor, "?search=b-100")).containsExactly("30.00");
        assertThat(amounts(visitor, "?search=nothing%25")).isEmpty();
        assertThat(visitor.get("/me/payments?show=NONSENSE").statusCode()).isEqualTo(400);
        assertThat(visitor.get("/me/payments?cursor=x").statusCode()).isEqualTo(400);
        assertThat(visitor.get("/me/payments?limit=101").statusCode()).isEqualTo(400);

        List<String> seen = new ArrayList<>();
        String next = "";
        do {
            String page = visitor.get("/me/payments?limit=1" + next).body();
            seen.addAll(all("\"amount\":\"([0-9.]+)\"", page));
            next = all("\"next\":\"([^\"]+)\"", page).stream().findFirst().map(cursor -> "&cursor=" + cursor).orElse(null);
        } while (next != null);
        assertThat(seen).as("page by page").containsExactly("5000.00", "30.00", "20.00", "1000.00");

        assertThat(visitor.get("/me").body()).contains("\"balance\":\"950.00\"", "\"onItsWay\":\"30.00\"", "\"email\":\"" + email + "\"");
        String toHim = all("\"id\":\"([^\"]+)\"", visitor.get("/me/payments?search=lunch").body()).getFirst();
        String details = visitor.get("/me/payments/" + toHim).body();
        assertThat(details).contains("\"note\":\"Lunch 100%\"", "\"what\":\"COMPLETED\"", "Your account", "A customer", "\"debit\":\"20.00\"");
        String forHim = bongani.get("/me/payments/" + toHim).body();
        assertThat(forHim).contains("\"direction\":\"IN\"", "Your account").as("the note is the sender's").doesNotContain("Lunch", "Thandi");

        // Somebody else's, one that never existed, and one that was refused and never reached him look the same.
        String toTheBank = all("\"id\":\"([^\"]+)\"", visitor.get("/me/payments?show=ON_ITS_WAY").body()).getFirst();
        String refused = all("\"id\":\"([^\"]+)\"", visitor.get("/me/payments?show=FAILED").body()).getFirst();
        for (String id : List.of(toTheBank, refused, UUID.randomUUID().toString(), new UUID(0, 0).toString())) {
            HttpResponse<String> answer = bongani.get("/me/payments/" + id);
            assertThat(answer.statusCode()).as(id).isEqualTo(404);
            assertThat(answer.body()).doesNotContain(mine, bank);
        }
    }

    @Test
    void theStatementIsTheLedgersWithTheBalanceAfterEachMovement() throws Exception {
        String thandi = customer();
        Visitor bongani = new Visitor(port);
        bongani.signUp("Bongani", "b." + email, PASSWORD);
        bongani.logIn("b." + email, PASSWORD);
        visitor.post("/me/payments", "{\"accountNumber\":\"%s\",\"amount\":\"20\",\"note\":\"Lunch\"}".formatted(accountOf("b." + email)));
        visitor.post("/me/payments", "{\"bank\":\"%s\",\"accountNumber\":\"B-100\",\"amount\":\"30\"}".formatted(bank()));

        String mine = visitor.get("/me/statement").body();
        assertThat(all("\"balanceAfter\":\"([0-9.]+)\"", mine)).containsExactly("950.00", "980.00", "1000.00");
        assertThat(all("\"type\":\"([A-Z_]+)\"", mine)).containsExactly("PAYMENT_ACCEPTED", "ON_US_TRANSFER", "SIGN_UP_CREDIT");
        assertThat(mine).contains("Lunch").doesNotContain("Bongani");
        String his = bongani.get("/me/statement").body();
        assertThat(all("\"balanceAfter\":\"([0-9.]+)\"", his)).containsExactly("1020.00", "1000.00");
        assertThat(his).contains(thandi).doesNotContain("Lunch");
        assertThat(visitor.get("/me/statement?to=2020-01-01T00:00:00Z").body()).contains("\"items\":[]");
        assertThat(visitor.get("/me/statement?from=2020-01-02T00:00:00Z&to=2020-01-01T00:00:00Z").statusCode()).isEqualTo(400);
    }

    @Test
    void aNoteBelongsToTheRequestAndCanBeForgotten() throws Exception {
        customer();
        String his = "bongani." + UUID.randomUUID() + "@example.com";
        Visitor bongani = new Visitor(port);
        bongani.signUp("Bongani", his, PASSWORD);
        String body = "{\"accountNumber\":\"%s\",\"amount\":\"1\",\"note\":\"%s\"}";
        String word = "word" + unique;
        assertThat(visitor.send("POST", "/me/payments", body.formatted(accountOf(his), word), "k").statusCode()).isEqualTo(201);
        assertThat(visitor.send("POST", "/me/payments", body.formatted(accountOf(his), word), "k").headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(visitor.send("POST", "/me/payments", body.formatted(accountOf(his), "another"), "k").statusCode()).as("the same key, another request").isEqualTo(422);
        assertThat(visitor.post("/me/payments", body.formatted(accountOf(his), "x".repeat(141))).body()).contains("at most 140 characters");
        assertThat(placesWith(word)).containsExactly("customer_payment_note.note");

        assertThat(visitor.post("/me/deletion", "{\"password\":\"" + PASSWORD + "\"}").statusCode()).isEqualTo(204);
        assertThat(placesWith(word)).isEmpty();
    }

    @Test
    void aNewPasswordReplacesTheOldOneAndEndsTheOtherSessions(CapturedOutput log) throws Exception {
        customer();
        Visitor otherBrowser = new Visitor(port);
        otherBrowser.logIn(email, PASSWORD);
        String next = "another sentence " + unique;
        String body = "{\"password\":\"%s\",\"newPassword\":\"%s\"}";

        assertThat(visitor.post("/me/password", body.formatted("not my password", next)).body()).contains("That is not your password.");
        assertThat(visitor.post("/me/password", body.formatted(PASSWORD, "short")).body()).contains("12 characters");
        assertThat(visitor.post("/me/password", body.formatted(PASSWORD, email)).statusCode()).isEqualTo(422);
        assertThat(otherBrowser.get("/me").statusCode()).as("nothing has changed yet").isEqualTo(200);
        assertThat(visitor.post("/me/password", body.formatted(PASSWORD, next)).statusCode()).isEqualTo(204);

        assertThat(visitor.get("/me").statusCode()).as("who changed it stays").isEqualTo(200);
        assertThat(otherBrowser.get("/me").statusCode()).as("everybody else has to log in again").isEqualTo(401);
        assertThat(new Visitor(port).logIn(email, PASSWORD)).contains("error");
        assertThat(new Visitor(port).logIn(email, next)).isEqualTo("/account/index.html");
        assertThat(log.getAll()).doesNotContain(next);
    }

    @Test
    void nobodyElseGetsIntoACustomersAccount() throws Exception {
        assertThat(visitor.get("/me").statusCode()).as("without a login").isEqualTo(401);
        visitor.get("/console/login.html");
        assertThat(visitor.post("/login/guest", "").statusCode()).isEqualTo(204);
        assertThat(visitor.get("/me").statusCode()).as("as a guest").isEqualTo(403);
        assertThat(visitor.logIn("operator", "correct horse battery")).as("the operator still lands on the overview").isEqualTo("/console/overview.html");
        assertThat(visitor.get("/me").statusCode()).as("as the operator").isEqualTo(403);
        assertThat(visitor.get("/account/index.html").headers().firstValue("Location")).get().asString().endsWith("/console/overview.html");
    }

    @Test
    void oneCustomerPaysAnotherAndNeitherSeesMoreThanTheirOwn() throws Exception {
        String thandi = customer();
        Visitor bongani = new Visitor(port);
        bongani.signUp("Bongani", "b." + email, PASSWORD);
        bongani.logIn("b." + email, PASSWORD);
        String his = accountOf("b." + email);

        HttpResponse<String> sent = visitor.post("/me/payments", "{\"accountNumber\":\" %s \",\"amount\":\"250\"}".formatted(his.toLowerCase()));
        assertThat(sent.statusCode()).isEqualTo(201);
        assertThat(sent.body()).contains("\"state\":\"COMPLETED\"", "\"amount\":\"250.00\"");

        assertThat(visitor.get("/me").body()).contains("\"balance\":\"750.00\"").doesNotContain("Bongani", his);
        assertThat(bongani.get("/me").body()).contains("\"balance\":\"1250.00\"").doesNotContain("\"Thandi\"", thandi);
        assertThat(visitor.get("/me/payments").body()).contains("\"direction\":\"OUT\"", his).doesNotContain("Bongani");
        assertThat(bongani.get("/me/payments").body()).contains("\"direction\":\"IN\"", thandi).doesNotContain("Thandi");

        // There is no field for a payer. One that somebody adds is refused or ignored, and never used.
        bongani.post("/me/payments", "{\"payerAccountId\":%d,\"payer\":\"%s\",\"accountNumber\":\"%s\",\"amount\":\"1\"}"
                .formatted(ledger.accountByCode(thandi).orElseThrow().id().value(), thandi, his));
        assertThat(visitor.get("/me").body()).contains("\"balance\":\"750.00\"");
    }

    @Test
    void aRepeatedPaymentIsMadeOnceAndKeysBelongToOneCustomer() throws Exception {
        customer();
        Visitor bongani = new Visitor(port);
        bongani.signUp("Bongani", "b." + email, PASSWORD);
        bongani.logIn("b." + email, PASSWORD);
        String third = bank();
        String body = "{\"bank\":\"%s\",\"accountNumber\":\"B-100\",\"amount\":\"10.00\"}".formatted(third);

        HttpResponse<String> first = visitor.send("POST", "/me/payments", body, "same-key");
        HttpResponse<String> again = visitor.send("POST", "/me/payments", body, "same-key");
        HttpResponse<String> other = bongani.send("POST", "/me/payments", body, "same-key");

        assertThat(first.statusCode()).isEqualTo(202);
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(again.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(other.statusCode()).as("somebody else's key is not in the way").isEqualTo(202);
        assertThat(other.body()).isNotEqualTo(first.body());
        assertThat(visitor.get("/me").body()).contains("\"balance\":\"990.00\"");
    }

    @Test
    void paymentsThatCannotBeMadeSayWhy() throws Exception {
        String mine = customer();
        assertThat(visitor.post("/me/payments", "{\"accountNumber\":\"CUST-NOBODY\",\"amount\":\"1\"}").body()).contains("Nobody at Settle");
        assertThat(visitor.post("/me/payments", "{\"accountNumber\":\"SIM-FUNDING-ZAR\",\"amount\":\"1\"}").body()).contains("Nobody at Settle");
        assertThat(visitor.post("/me/payments", "{\"accountNumber\":\"%s\",\"amount\":\"1\"}".formatted(mine)).statusCode()).isEqualTo(422);
        assertThat(visitor.post("/me/payments", "{\"bank\":\"NOBANK\",\"accountNumber\":\"B-100\",\"amount\":\"1\"}").statusCode()).isEqualTo(422);
        for (String amount : List.of("0", "-5", "1.001", "ten", "")) {
            assertThat(visitor.post("/me/payments", "{\"bank\":\"%s\",\"accountNumber\":\"B-100\",\"amount\":\"%s\"}".formatted(bank(), amount)).statusCode())
                    .as(amount).isIn(400, 422);
        }
        assertThat(visitor.post("/me/payments", "{\"bank\":\"%s\",\"accountNumber\":\"B-100\",\"amount\":\"1000.01\"}".formatted(bank())).body())
                .contains("\"state\":\"REJECTED\"", "INSUFFICIENT_FUNDS");
        assertThat(visitor.get("/me").body()).contains("\"balance\":\"1000.00\"");
    }

    @Test
    void aCustomerCanMakeSoManyPaymentsInADay() throws Exception {
        customer();
        String body = "{\"bank\":\"%s\",\"accountNumber\":\"B-100\",\"amount\":\"1\"}".formatted(bank());
        for (int i = 0; i < 4; i++) {
            assertThat(visitor.send("POST", "/me/payments", body, "key-" + i).statusCode()).isEqualTo(202);
        }
        HttpResponse<String> fifth = visitor.send("POST", "/me/payments", body, "key-4");
        assertThat(fifth.statusCode()).isEqualTo(429);
        assertThat(fifth.body()).contains("4 payments in the last 24 hours");
        assertThat(visitor.send("POST", "/me/payments", body, "key-3").statusCode()).as("an answer given before is given again").isEqualTo(202);
    }

    @Test
    void whoDeletesTheirAccountIsForgottenAndTheLedgerStillBalances() throws Exception {
        String account = customer();
        String his = "bongani." + UUID.randomUUID() + "@example.com";
        Visitor bongani = new Visitor(port);
        bongani.signUp("Bongani", his, PASSWORD);
        bongani.logIn(his, PASSWORD);
        visitor.post("/me/payments", "{\"accountNumber\":\"%s\",\"amount\":\"300\"}".formatted(accountOf(his)));
        Visitor otherBrowser = new Visitor(port);
        otherBrowser.logIn(email, PASSWORD);
        assertThat(otherBrowser.get("/me").statusCode()).isEqualTo(200);

        assertThat(visitor.post("/me/deletion", "{\"password\":\"not my password\"}").statusCode()).isEqualTo(422);
        assertThat(visitor.get("/me").body()).contains("\"balance\":\"700.00\"");
        assertThat(visitor.post("/me/deletion", "{\"password\":\"" + PASSWORD + "\"}").statusCode()).isEqualTo(204);

        assertThat(visitor.get("/me").statusCode()).isEqualTo(401);
        assertThat(otherBrowser.get("/me").statusCode()).as("signed in elsewhere").isEqualTo(401);
        assertThat(visitor.logIn(email, PASSWORD)).contains("error");
        assertThat(placesWith(unique)).as("columns that still hold the email").isEmpty();

        assertThat(ledger.balance(ledger.accountByCode(account).orElseThrow().id()).holderAmount().minorUnits()).isZero();
        HttpResponse<String> tooLate = bongani.post("/me/payments", "{\"accountNumber\":\"%s\",\"amount\":\"1\"}".formatted(account));
        assertThat(tooLate.body()).as("the number is known and takes nothing").contains("\"state\":\"REJECTED\"");

        assertThat(visitor.signUp("Thandi", email, PASSWORD).statusCode()).as("and may come back").isEqualTo(204);
        assertThat(accountOf(email)).isNotEqualTo(account);
    }

    @Test
    void aClosedAccountTakesNoMoney() throws Exception {
        String account = customer();
        visitor.post("/me/deletion", "{\"password\":\"" + PASSWORD + "\"}");
        customer();
        HttpResponse<String> sent = visitor.post("/me/payments", "{\"accountNumber\":\"%s\",\"amount\":\"1\"}".formatted(account));
        assertThat(sent.body()).contains("\"state\":\"REJECTED\"", "ACCOUNT_CLOSED");
        assertThat(visitor.get("/me").body()).contains("\"balance\":\"1000.00\"");

        String bank = bank();
        HttpResponse<String> fromABank = HttpClient.newHttpClient().send(HttpRequest.newBuilder(java.net.URI.create(
                "http://localhost:" + port + "/participants/" + bank + "/instructions")).header("Content-Type", "application/json")
                .header("Settle-Participant-Token", "bank-secret").POST(HttpRequest.BodyPublishers.ofString("""
                {"messageId":"M-%1$s","endToEndId":"E-%1$s","amount":"3.00","currency":"ZAR","debtorName":"Lerato","debtorAccount":"ACC-1",
                 "debtorAgent":"%2$s","creditorName":"Thandi","creditorAccount":"%3$s","creditorAgent":"SETTLE"}""".formatted(unique, bank, account))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(fromABank.body()).contains("RJCT", "AC04");

        long id = ledger.accountByCode(account).orElseThrow().id().value();
        HttpResponse<String> deposit = HttpClient.newHttpClient().send(HttpRequest.newBuilder(java.net.URI.create(
                "http://localhost:" + port + "/sim/accounts/" + id + "/deposits")).header("Content-Type", "application/json").header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("operator:correct horse battery".getBytes(StandardCharsets.UTF_8)))
                .POST(HttpRequest.BodyPublishers.ofString("{\"amount\":\"5\"}")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(deposit.statusCode()).isEqualTo(409);
    }

    /** An operator can return what came in. The customer sees where it went. */
    @Test
    void moneyThatWasSentBackIsCalledThat() throws Exception {
        String unique = UUID.randomUUID().toString();
        String account = customer();
        String bank = bank();
        HttpResponse<String> fromABank = HttpClient.newHttpClient().send(HttpRequest.newBuilder(java.net.URI.create(
                "http://localhost:" + port + "/participants/" + bank + "/instructions")).header("Content-Type", "application/json")
                .header("Settle-Participant-Token", "bank-secret").POST(HttpRequest.BodyPublishers.ofString("""
                {"messageId":"M-%1$s","endToEndId":"E-%1$s","amount":"3.00","currency":"ZAR","debtorName":"Lerato","debtorAccount":"ACC-1",
                 "debtorAgent":"%2$s","creditorName":"Thandi","creditorAccount":"%3$s","creditorAgent":"SETTLE"}""".formatted(unique, bank, account))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(fromABank.body()).contains("ACSC");
        UUID received = jdbc.sql("SELECT id FROM incoming_payment WHERE end_to_end_id = ?").param("E-" + unique).query(UUID.class).single();
        HttpResponse<String> returned = HttpClient.newHttpClient().send(HttpRequest.newBuilder(java.net.URI.create(
                "http://localhost:" + port + "/ops/incoming-payments/" + received + "/return")).header("Content-Type", "application/json").header("Idempotency-Key", unique)
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("operator:correct horse battery".getBytes(StandardCharsets.UTF_8)))
                .POST(HttpRequest.BodyPublishers.ofString("{\"reason\":\"sent by mistake\"}")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(returned.statusCode()).as(returned.body()).isEqualTo(202);

        String mine = visitor.get("/me/payments").body();
        assertThat(mine).containsPattern("\"direction\":\"OUT\"[^}]*\"sentBack\":true").containsPattern("\"direction\":\"IN\"[^}]*\"sentBack\":false")
                .doesNotContain("Lerato", "operator");
    }

    @Test
    void anAccountStaysWhileMoneyIsOnItsWay() throws Exception {
        customer();
        visitor.post("/me/payments", "{\"bank\":\"%s\",\"accountNumber\":\"B-100\",\"amount\":\"10\"}".formatted(bank()));
        HttpResponse<String> refused = visitor.post("/me/deletion", "{\"password\":\"" + PASSWORD + "\"}");
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(refused.body()).contains("still on its way");
        assertThat(visitor.get("/me").body()).as("nothing has changed").contains("\"firstName\":\"Thandi\"", "\"balance\":\"990.00\"");
    }

    @Test
    void passwordsAndEmailsStayOutOfTheLogAndOutOfEveryOtherTable(CapturedOutput log) throws Exception {
        String password = "secret sentence " + unique.substring(0, 4) + "-zq";
        visitor.signUp("Thandi", email, password);
        visitor.signUp("Thandi", "no-email-" + password, password);
        visitor.logIn(email, password + " wrong");
        visitor.logIn(email, password);
        visitor.get("/me");
        visitor.post("/me/deletion", "{\"password\":\"" + password + " wrong\"}");

        assertThat(placesWith(password)).as("columns with the password").isEmpty();
        assertThat(placesWith(unique)).as("columns with the email").containsExactly("customer.email");
        assertThat(log.getAll()).doesNotContain(password, email).contains("A customer signed up");
    }

    private String customer() throws Exception {
        assertThat(visitor.signUp("Thandi", email, PASSWORD).statusCode()).isEqualTo(204);
        assertThat(visitor.logIn(email, PASSWORD)).isEqualTo("/account/index.html");
        return accountOf(email);
    }

    /** One that does not answer, so that what is sent to it stays on its way. */
    private String bank() {
        String code = "CUS" + unique.substring(0, 6).toUpperCase();
        participants.upsert(code, "Bank", "http://localhost:1");
        return code;
    }

    private String accountOf(String address) {
        return jdbc.sql("SELECT account_code FROM customer WHERE email = ?").param(address).query(String.class).single();
    }

    private long customers() {
        return jdbc.sql("SELECT count(*) FROM customer WHERE lower(email) = lower(?)").param(email).query(Long.class).single();
    }

    private long accounts() {
        return jdbc.sql("SELECT count(*) FROM account").query(Long.class).single();
    }

    private long given() {
        return jdbc.sql("SELECT count(*) FROM journal_entry WHERE entry_type = 'SIGN_UP_CREDIT'").query(Long.class).single();
    }

    private long credits(String account) {
        return jdbc.sql("SELECT count(*) FROM posting p JOIN account a ON a.id = p.account_id WHERE a.code = ? AND p.amount = -100000")
                .param(account).query(Long.class).single();
    }

    private static List<String> amounts(Visitor who, String query) throws Exception {
        return all("\"amount\":\"([0-9.]+)\"", who.get("/me/payments" + query).body());
    }

    private static List<String> all(String pattern, String text) {
        return Pattern.compile(pattern).matcher(text).results().map(found -> found.group(1)).toList();
    }

    private String operator(String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + path))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("operator:correct horse battery".getBytes(StandardCharsets.UTF_8)))
                .build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    /** Every column of every table that holds this text, also inside stored objects. */
    private List<String> placesWith(String text) {
        List<String> found = new ArrayList<>();
        jdbc.sql("""
                SELECT table_name, column_name FROM information_schema.columns
                 WHERE table_schema = 'settle' AND data_type IN ('text', 'character varying', 'character', 'bytea', 'json', 'jsonb', 'uuid')
                   AND table_name IN (SELECT tablename FROM pg_tables WHERE schemaname = 'settle')
                   AND table_name <> 'flyway_schema_history' ORDER BY 1, 2
                """).query((rs, row) -> List.of(rs.getString(1), rs.getString(2))).list().forEach(column -> {
                    // What is kept in a session is stored as bytes, with the text readable in between.
                    boolean bytes = column.equals(List.of("spring_session_attributes", "attribute_bytes"));
                    long rows = jdbc.sql("SELECT count(*) FROM " + column.get(0) + " WHERE "
                            + (bytes ? "position(convert_to(:text, 'UTF8') in " + column.get(1) + ")" : "position(:text in " + column.get(1) + "::text)") + " > 0")
                            .param("text", text).query(Long.class).single();
                    if (rows > 0) {
                        found.add(column.get(0) + "." + column.get(1));
                    }
                });
        return found;
    }
}
