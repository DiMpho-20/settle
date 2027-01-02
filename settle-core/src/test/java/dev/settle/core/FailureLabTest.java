package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedBankProcess;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/**
 * The failure lab with the timings of the online installation (render.yaml), which give a sleeping bank
 * minutes to wake. A run asks for a shorter life of its instruction, so it still ends while someone watches.
 * One bank keeps its books in a journal, as in Docker Compose, and the other only in memory, as online.
 */
class FailureLabTest {

    @TempDir static Path directory;
    static IsolatedDatabase database;
    static ConfigurableApplicationContext settle;
    static SimulatedBankProcess withJournal;
    static SimulatedBankProcess inMemory;
    static RestClient http;

    @BeforeAll
    static void start() {
        database = IsolatedDatabase.create(2);
        settle = new SpringApplicationBuilder(SettleApplication.class).run("--server.port=0",
                "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name()),
                "--settle.resolution.instruction-lifetime=3m",
                "--settle.resolution.report-deadline=4m",
                "--settle.outbox.max-attempts=40",
                "--settle.settlement.cycle-length=3s",
                "--settle.settlement.poll-interval=200ms",
                "--settle.reconciliation.poll-interval=200ms",
                "--settle.switch.participants[0].code=SIMA",
                "--settle.switch.participants[0].base-url=http://localhost:1");
        String url = "http://localhost:" + settle.getEnvironment().getProperty("local.server.port");
        withJournal = new SimulatedBankProcess("SIMA", List.of("B-200"), directory.resolve("bank.jsonl"), url).start();
        inMemory = new SimulatedBankProcess("SIMM", List.of("B-200"), null, url).start();
        connect("SIMA", withJournal);
        connect("SIMM", inMemory);
        http = RestClient.builder().baseUrl(url).defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
    }

    private static void connect(String code, SimulatedBankProcess bank) {
        settle.getBean(ParticipantRegistry.class).upsert(code, "Bank " + code, bank.url());
    }

    @AfterAll
    static void stop() {
        withJournal.close();
        inMemory.close();
        settle.close();
        database.close();
    }

    /** All at once: a failure meets only the payment of its own run. */
    @Test
    void everyFailureEndsAsItSaysWithTheTimingsOfTheOnlineInstallation() {
        Map<String, Long> expected = new LinkedHashMap<>();
        expected.put("LOSE_INSTRUCTION", 0L);
        expected.put("DELIVER_LATE", 0L);
        expected.put("LOSE_ANSWER", 1L);
        expected.put("STALL_ANSWER", 1L);
        expected.put("BANK_DOWN", 1L);
        expected.put("ANSWER_TWICE", 1L);
        expected.put("CONTRADICT", 1L);
        for (String bank : List.of("SIMA", "SIMM")) {
            Map<String, Map<?, ?>> runs = new LinkedHashMap<>();
            expected.keySet().forEach(scenario -> runs.put(scenario, started(bank, scenario)));
            if (bank.equals("SIMA")) {
                continue; // it only has to leave the other bank's runs alone
            }
            runs.forEach((scenario, run) -> {
                long longest = ((Number) run.get("givesUpAfterSeconds")).longValue();
                assertThat(longest).as("what the page waits").isBetween(20L, 150L);
                String payment = (String) run.get("paymentId");
                Await.until(Duration.ofSeconds(longest), () -> ended(payment));
                Map<?, ?> books = get("/sim/lab/runs/" + payment + "/books");
                assertThat(((Number) books.get("timesPaid")).longValue()).as(scenario).isEqualTo(expected.get(scenario));
                assertThat(books.get("payerHas")).as(scenario).isEqualTo(expected.get(scenario) == 1 ? "0.00" : "250.00");
                assertThat((List<?>) books.get("violations")).isEmpty();
            });
        }
    }

    @Test
    void theLabSaysHowLongARunTakesHere() {
        Map<?, ?> plan = get("/sim/lab?bank=SIMA");
        assertThat(plan.get("instructionLifetimeSeconds")).as("shorter than the 3 minutes of other payments").isEqualTo(20);
        assertThat(option(plan, "LOSE_INSTRUCTION").get("expectedSeconds")).isEqualTo(26);
        assertThat(option(plan, "LOSE_ANSWER").get("expectedSeconds")).isEqualTo(3);
    }

    @Test
    void aBankWithAJournalSurvivesACrash() {
        assertThat(option(get("/sim/lab?bank=SIMA"), "CRASH_BANK").get("available")).isEqualTo(true);
        String payment = (String) started("SIMA", "CRASH_BANK").get("paymentId");
        Await.until(Duration.ofSeconds(15), () -> !withJournal.isRunning());
        withJournal.start();
        connect("SIMA", withJournal);
        Await.until(Duration.ofSeconds(60), () -> ended(payment));
        assertThat(get("/sim/lab/runs/" + payment + "/books")).containsEntry("timesPaid", 1).containsEntry("payerHas", "0.00");
    }

    /** It would forget that it paid, and then say that it never received the payment. */
    @Test
    void aBankWithoutAJournalIsNotMadeToCrash() {
        Map<?, ?> plan = get("/sim/lab?bank=SIMM");
        assertThat(plan.get("keepsBooks")).isEqualTo(false);
        assertThat(option(plan, "CRASH_BANK").get("available")).isEqualTo(false);
        assertThat((String) option(plan, "CRASH_BANK").get("unavailableBecause")).contains("keeps its books in memory");

        ResponseEntity<Map> refused = start("SIMM", "CRASH_BANK");
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody().get("type")).isEqualTo("https://settle.dev/problems/scenario-unavailable");
        assertThat(inMemory.isRunning()).isTrue();
    }

    /**
     * A bank that restarted does not know what it booked before. Its statement would have lines missing,
     * and every one of them would look like a payment that Settle made up.
     */
    @Test
    void aBankThatLostItsBooksIsNotComparedWithSettle() {
        SimulatedBankProcess bank = new SimulatedBankProcess("SIML", List.of("B-200"), null, address()).start();
        try {
            connect("SIML", bank);
            String payment = (String) started("SIML", "ANSWER_TWICE").get("paymentId");
            Await.until(Duration.ofSeconds(10), () -> ended(payment));
            bank.close();
            bank.start();
            connect("SIML", bank);

            long cycle = database.jdbc().sql("SELECT settlement_cycle_id FROM payment WHERE id = ?").param(UUID.fromString(payment))
                    .query(Long.class).single();
            Await.until(Duration.ofSeconds(20), () -> !refusals(cycle).isEmpty());
            assertThat(refusals(cycle)).containsExactly("LOST 1");
            // If the bank gave its statement before it stopped there is nothing to refuse, so this was the restarted one.
            Await.until(Duration.ofSeconds(20), () -> database.jdbc().sql("""
                            SELECT count(*) FROM participant_statement s JOIN settlement_cycle c ON c.id = s.cycle_id
                             WHERE s.participant_code = 'SIML' AND c.opens_at > (SELECT closes_at FROM settlement_cycle WHERE id = ?)
                            """).param(cycle).query(Long.class).single() > 0);
            assertThat(refusals(cycle)).as("asked once, and later statements are compared again").containsExactly("LOST 1");
            assertThat(database.jdbc().sql("SELECT count(*) FROM reconciliation_item WHERE payment_id = ?").param(UUID.fromString(payment))
                    .query(Long.class).single()).as("no false difference").isZero();
        } finally {
            bank.close();
            database.jdbc().sql("UPDATE participant SET base_url = 'http://localhost:1' WHERE code = 'SIML'").update();
        }
    }

    @Test
    void whatIsNotARunHasNoBooksHere() {
        assertThat(start("NOBANK", "LOSE_ANSWER").getStatusCode().value()).isEqualTo(404);
        assertThat(start("SIMA", "NORMAL").getStatusCode().value()).isEqualTo(400);
        assertThat(http.get().uri("/sim/lab/runs/{id}/books", UUID.randomUUID()).retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(404);
        assertThat(new InvariantChecker(database.jdbc()).check()).isEmpty();
    }

    private static String address() {
        return "http://localhost:" + settle.getEnvironment().getProperty("local.server.port");
    }

    private static List<String> refusals(long cycle) {
        return database.jdbc().sql("SELECT kind || ' ' || times FROM refused_statement WHERE participant_code = 'SIML' AND cycle_id = ?")
                .param(cycle).query(String.class).list();
    }

    private static ResponseEntity<Map> start(String bank, String scenario) {
        return http.post().uri("/sim/lab/runs").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("bank", bank, "scenario", scenario)).retrieve().toEntity(Map.class);
    }

    private static Map<?, ?> started(String bank, String scenario) {
        ResponseEntity<Map> run = start(bank, scenario);
        assertThat(run.getStatusCode().value()).as(String.valueOf(run.getBody())).isEqualTo(202);
        return run.getBody();
    }

    private static boolean ended(String payment) {
        String state = (String) http.get().uri("/payments/{id}", payment).retrieve().body(Map.class).get("state");
        return List.of("CLEARED", "SETTLED", "REVERSED").contains(state);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> get(String uri) {
        return http.get().uri(uri).retrieve().body(Map.class);
    }

    private static Map<?, ?> option(Map<?, ?> plan, String scenario) {
        return ((List<Map<?, ?>>) plan.get("scenarios")).stream().filter(option -> scenario.equals(option.get("scenario"))).findFirst().orElseThrow();
    }
}
