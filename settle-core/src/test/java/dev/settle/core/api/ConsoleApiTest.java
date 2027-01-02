package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedBankProcess;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/** What the operator console reads, and the failure lab's control of a bank. */
@IntegrationTest
@TestPropertySource(properties = PostgresTestcontainer.OWN_DATABASE) // it reads lists that hold at most 100 items
class ConsoleApiTest {

    @LocalServerPort
    int port;

    @Autowired
    ParticipantRegistry participants;

    @Autowired
    MutableClock clock;

    @Autowired
    HikariDataSource pool;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    MeterRegistry meters;

    RestClient http;
    EndToEndClient settle;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        settle = new EndToEndClient(http);
        participants.upsert("DESKTEST", "Unreachable bank", "http://localhost:1");
    }

    @AfterEach
    void tearDown() {
        clock.reset();
    }

    @Test
    void anUnknownPaymentCanBeResolvedOnlyOnceItsInstructionCannotArrive() {
        String payment = unknownPayment();

        Map<String, Object> early = openItem(payment);
        assertThat(early).containsEntry("canResolve", false).containsEntry("retryableEvent", null);
        assertThat(early.get("resolvableFrom")).isNotNull();
        assertThat(resolve(payment)).as("the screen and the rule agree").isEqualTo(409);

        clock.advance(Duration.ofSeconds(26));

        assertThat(openItem(payment)).containsEntry("canResolve", true);
        assertThat(resolve(payment)).isEqualTo(200);
        assertThat(open(byPayment(payment))).isEmpty();
        assertThat(finished()).anySatisfy(row -> assertThat(row).containsEntry("id", payment)
                .containsEntry("state", "REVERSED").containsEntry("payee", "DESKTEST X-1").containsEntry("amount", "4.00"));
    }

    /** R-18. It used to run about ten queries for each open payment. */
    @Test
    void theDeskNeedsNoMoreQueriesForMoreOpenPayments() {
        unknownPayment();
        get("/ops/desk");
        long few = queriesOf(() -> get("/ops/desk"));
        List<String> more = java.util.stream.IntStream.range(0, 8).mapToObj(i -> unknownPayment()).toList();

        assertThat(queriesOf(() -> assertThat(open(item -> more.contains(((Map<?, ?>) item.get("payment")).get("id")))).hasSize(8)))
                .isEqualTo(few);
    }

    /** Statements on the shared connections. Nothing runs in the background here once the payments have been sent. */
    private long queriesOf(Runnable work) {
        long before = meters.get("hikaricp.connections.usage").timer().count();
        work.run();
        return meters.get("hikaricp.connections.usage").timer().count() - before;
    }

    @Test
    void theLastFinishedPaymentsAreReadFromAnIndex() {
        List<String> plan = tx.execute(status -> {
            jdbc.sql("SET LOCAL enable_seqscan = off").update();
            return jdbc.sql("EXPLAIN SELECT id FROM payment p WHERE p.next_check_at IS NULL ORDER BY p.updated_at DESC, p.id LIMIT 20")
                    .query(String.class).list();
        });
        assertThat(String.join("\n", plan)).contains("payment_finished_idx").doesNotContain("Sort");
    }

    @Test
    void historyTellsTheWholeStoryInOrder() {
        String payment = unknownPayment();
        clock.advance(Duration.ofSeconds(26));
        resolve(payment);

        List<Map<String, Object>> events = list(get("/ops/payments/" + payment + "/history").get("events"));

        assertThat(events).extracting(e -> e.get("kind") + " " + e.get("what")).containsExactly(
                "STATE RECEIVED", "STATE ACCEPTED", "DELIVERY CONNECTION_ERROR", "STATE UNKNOWN",
                "STATE REVERSED", "OPERATOR REVERSE");
        assertThat(events.getLast()).containsEntry("operator", "thandi").containsEntry("detail", "the bank never got it");
    }

    @Test
    void historyShowsEveryLedgerEntryOfThePaymentWithBothSides() {
        String payment = unknownPayment();
        clock.advance(Duration.ofSeconds(26));
        resolve(payment);

        Map<String, Object> history = get("/ops/payments/" + payment + "/history");
        String payer = (String) ((Map<?, ?>) history.get("payment")).get("payer");
        List<Map<String, Object>> entries = list(history.get("entries"));

        assertThat(entries).extracting(e -> e.get("type")).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_REVERSED");
        assertThat(entries).allSatisfy(e -> assertThat(e).containsEntry("currency", "ZAR").containsKeys("id", "createdAt"));
        assertThat(lines(entries.getFirst())).containsExactly(payer + " debit 4.00", "Payments in transit ZAR credit 4.00");
        assertThat(lines(entries.getLast())).containsExactly("Payments in transit ZAR debit 4.00", payer + " credit 4.00");
        assertThat(history).as("it never cleared").containsEntry("settlementCycleId", null);

        assertThat(get("/ops/ledger-entries/" + entries.getLast().get("id"))).isEqualTo(entries.getLast());
        assertThat(http.get().uri("/ops/ledger-entries/0").retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void pollingDoesNotUseUpTheConnectionPool() {
        String payment = pay("DESKTEST", "X-1");
        for (int i = 0; i < 2 * pool.getMaximumPoolSize(); i++) {
            assertThat(get("/ops/payments/" + payment + "/history")).containsKey("events");
            assertThat(get("/ops/desk")).containsKey("open");
        }
        Await.until(() -> pool.getHikariPoolMXBean().getActiveConnections() == 0);
    }

    @Test
    void anOnUsPaymentIsFinishedAndNamesItsPayee() {
        long payer = settle.openAccount("10.00");
        long payee = settle.openAccount(null);
        ApiFixtures.pay(http, UUID.randomUUID().toString(),
                Map.of("payerAccountId", payer, "payeeAccountId", payee, "amount", "1.00", "currency", "ZAR"));

        String name = (String) get("/accounts/" + payee).get("name");
        assertThat(finished()).anySatisfy(row -> assertThat(row).containsEntry("payee", name).containsEntry("state", "COMPLETED"));
    }

    @Test
    void anUnreviewedConflictIsOpenUntilSomeoneReviewsIt() {
        try (var bank = new SimulatedBankProcess("LABTEST", List.of("L-1"), null, "http://localhost:" + port).start()) {
            participants.upsert("LABTEST", "Lab bank", bank.url());
            assertThat(scenario("LABTEST", "CONTRADICT")).isEqualTo(204);
            String payment = pay("LABTEST", "L-1");
            Predicate<Map<String, Object>> contradicted = byPayment(payment).and(item -> item.get("conflict") != null);
            Await.until(() -> !open(contradicted).isEmpty());

            Map<String, Object> item = open(contradicted).getFirst();
            assertThat(item).containsEntry("canResolve", false);
            Map<?, ?> conflict = (Map<?, ?>) item.get("conflict");
            assertThat(conflict.get("reportedStatus")).isEqualTo("RJCT");

            post("/ops/conflicting-reports/" + conflict.get("messageId") + "/review", Map.of("operator", "thandi", "reason", "called"));

            assertThat(open(byPayment(payment))).isEmpty();
            assertThat(get("/sim/banks/LABTEST/accounts/L-1")).containsEntry("balanceMinorUnits", 400);
        }
    }

    @Test
    void labScenarioLosesTheAnswerUntilTheBankIsNormalAgain() {
        try (var bank = new SimulatedBankProcess("LABTEST2", List.of("L-1"), null, "http://localhost:" + port).start()) {
            participants.upsert("LABTEST2", "Lab bank", bank.url());
            scenario("LABTEST2", "LOSE_ANSWER");
            String lost = pay("LABTEST2", "L-1");
            Await.until(() -> "UNKNOWN".equals(settle.paymentState(lost)));
            assertThat(bank.balance("L-1")).as("the bank paid all the same").isEqualTo(400);

            scenario("LABTEST2", "NORMAL");
            String fine = pay("LABTEST2", "L-1");
            Await.until(() -> "CLEARED".equals(settle.paymentState(fine)));
        }
    }

    @Test
    void labScenarioStopsTheAnswerHalfwayAndTheHistoryShowsATimeout() {
        try (var bank = new SimulatedBankProcess("LABTEST4", List.of("L-1"), null, "http://localhost:" + port).start()) {
            participants.upsert("LABTEST4", "Lab bank", bank.url());
            assertThat(scenario("LABTEST4", "STALL_ANSWER")).isEqualTo(204);

            String payment = pay("LABTEST4", "L-1");
            Await.until(() -> "UNKNOWN".equals(settle.paymentState(payment)));

            assertThat(get("/sim/banks/LABTEST4/accounts/L-1")).as("the bank paid").containsEntry("balanceMinorUnits", 400);
            assertThat(list(get("/ops/payments/" + payment + "/history").get("events")))
                    .extracting(e -> e.get("kind") + " " + e.get("what"))
                    .containsExactly("STATE RECEIVED", "STATE ACCEPTED", "DELIVERY TIMEOUT", "STATE UNKNOWN");
        }
    }

    @Test
    void everyScenarioIsOneTheBankUnderstands() {
        try (var bank = new SimulatedBankProcess("LABTEST3", List.of("L-1"), null, "http://localhost:" + port).start()) {
            participants.upsert("LABTEST3", "Lab bank", bank.url());
            for (var scenario : dev.settle.core.simulation.Scenario.values()) {
                assertThat(scenario("LABTEST3", scenario.name())).as(scenario.name()).isEqualTo(204);
            }
        }
    }

    @Test
    void unknownBankIs404AndAnUnreachableOne503() {
        assertThat(scenario("NOBANK", "NORMAL")).isEqualTo(404);
        assertThat(scenario("DESKTEST", "NORMAL")).isEqualTo(503);
        assertThat(scenario("DESKTEST", "SOMETHING_ELSE")).isEqualTo(400);
        assertThat(http.get().uri("/ops/payments/{id}/history", UUID.randomUUID()).retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void invariantsHoldOnTheLiveDatabase() {
        assertThat(list(get("/ops/invariants").get("violations"))).isEmpty();
    }

    @Test
    void rootShowsTheHomepageAndThePagesOfTheConsoleAreServed() {
        var home = http.get().uri("/").retrieve().toEntity(String.class);
        assertThat(home.getStatusCode().value()).isEqualTo(200);
        assertThat(home.getHeaders().getContentType()).isEqualTo(MediaType.TEXT_HTML);
        assertThat(home.getBody()).contains("<title>Settle: ", "href=\"/console/desk.html\"");
        for (String file : List.of("overview.html", "overview.js", "banks.html", "banks.js", "desk.html", "settlement.html", "lab.html", "console.css",
                "common.js", "desk.js", "settlement.js", "lab.js", "schibsted-grotesk.woff2")) {
            assertThat(http.get().uri("/console/" + file).retrieve().toBodilessEntity().getStatusCode().value())
                    .as(file).isEqualTo(200);
        }
    }

    @Test
    void theOverviewCountsTheLastDayAndWhatWaits() {
        Map<String, Object> before = get("/ops/overview");
        String payment = unknownPayment();
        Map<String, Object> after = get("/ops/overview");

        assertThat(number(after, "payments", "UNKNOWN") - number(before, "payments", "UNKNOWN")).isEqualTo(1);
        assertThat(number(((Map<?, ?>) after.get("waiting")), "inFlight", "UNKNOWN")).isPositive();
        assertThat(list(after.get("inTransit"))).singleElement().satisfies(sum -> assertThat(sum).containsEntry("currency", "ZAR"));
        assertThat(after.toString()).as("numbers only").doesNotContain("Bob", payment);

        clock.advance(Duration.ofHours(25));
        assertThat(number(get("/ops/overview"), "payments", "UNKNOWN")).as("made longer ago").isZero();
    }

    @Test
    void theBanksAreShownWithWhetherTheyAnswerAndWhatWasSaid() {
        try (var bank = new SimulatedBankProcess("SHOWN", List.of("L-1"), null, "http://localhost:" + port).start()) {
            participants.upsert("SHOWN", "Bank that answers", bank.url());
            String payment = pay("SHOWN", "L-1");
            Await.until(() -> List.of("CLEARED", "SETTLED").contains(settle.paymentState(payment)));
            unknownPayment();

            Map<String, Object> shown = bank("SHOWN");
            Map<?, ?> health = (Map<?, ?>) shown.get("health");
            assertThat(health.get("reachable")).isEqualTo(true);
            assertThat((Map<String, Object>) health.get("about")).containsEntry("profile", "RELIABLE").containsEntry("asUsual", true).containsEntry("keepsBooks", false);
            assertThat(((Map<?, ?>) ((Map<?, ?>) shown.get("activity")).get("outgoing")).values().toString()).as("one payment").isEqualTo("[1]");
            assertThat(((Map<?, ?>) shown.get("activity")).get("owed").toString()).isIn("[]", "[{amount=4.00, currency=ZAR}]"); // nothing once it is settled
            assertThat((Map<?, ?>) bank("DESKTEST").get("health")).extracting("reachable").isEqualTo(false);

            List<Map<String, Object>> messages = listFrom("/ops/banks/SHOWN/messages");
            assertThat(messages).extracting(m -> m.get("kind") + " " + m.get("what")).contains("INSTRUCTION DELIVERED", "REPORT ACSC");
            assertThat(messages).allSatisfy(m -> assertThat(m).containsEntry("paymentId", payment));
            assertThat(http.get().uri("/ops/banks/NOBANK/messages").retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(404);
        }
    }

    private Map<String, Object> bank(String code) {
        return listFrom("/ops/banks").stream().filter(bank -> code.equals(bank.get("code"))).findFirst().orElseThrow();
    }

    private List<Map<String, Object>> listFrom(String uri) {
        return http.get().uri(uri).retrieve().body(new org.springframework.core.ParameterizedTypeReference<>() {});
    }

    private static long number(Map<?, ?> answer, String part, String name) {
        Object number = ((Map<?, ?>) answer.get(part)).get(name);
        return number == null ? 0 : ((Number) number).longValue();
    }

    private String unknownPayment() {
        String payment = pay("DESKTEST", "X-1");
        Await.until(() -> "UNKNOWN".equals(settle.paymentState(payment)));
        return payment;
    }

    private String pay(String bank, String account) {
        return (String) settle.payOffUs(settle.openAccount("10.00"), bank, account, "Bob", "4.00").get("id");
    }

    private int resolve(String payment) {
        return post("/ops/payments/" + payment + "/resolution",
                Map.of("outcome", "REVERSED", "operator", "thandi", "reason", "the bank never got it"));
    }

    private int scenario(String bank, String scenario) {
        return http.put().uri("/sim/banks/{bank}/scenario", bank).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("scenario", scenario)).retrieve().toBodilessEntity().getStatusCode().value();
    }

    private int post(String uri, Map<String, Object> body) {
        return http.post().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity()
                .getStatusCode().value();
    }

    private Map<String, Object> openItem(String payment) {
        return open(byPayment(payment)).getFirst();
    }

    private List<Map<String, Object>> open(Predicate<Map<String, Object>> filter) {
        return list(get("/ops/desk").get("open")).stream().filter(filter).toList();
    }

    /** A-19. The time that is shown is the one that decides the order. */
    @Test
    void finishedPaymentsComeInTheOrderOfTheTimeTheyShow() {
        List<Instant> changed = finished().stream().map(row -> Instant.parse((String) row.get("changedAt"))).toList();
        assertThat(changed).isSortedAccordingTo(Comparator.reverseOrder());
    }

    private List<Map<String, Object>> finished() {
        return list(get("/ops/desk").get("finished"));
    }

    private static Predicate<Map<String, Object>> byPayment(String id) {
        return item -> id.equals(((Map<?, ?>) item.get("payment")).get("id"));
    }

    /** Each line as the account's name, the side and the amount. */
    private static List<String> lines(Map<String, Object> entry) {
        return list(entry.get("lines")).stream().map(line -> line.get("account")
                + (line.get("debit") != null ? " debit " + line.get("debit") : "")
                + (line.get("credit") != null ? " credit " + line.get("credit") : "")).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> get(String uri) {
        return http.get().uri(uri).retrieve().body(Map.class);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) {
        return (List<Map<String, Object>>) value;
    }
}
