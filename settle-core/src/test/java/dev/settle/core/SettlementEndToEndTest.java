package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.api.EndToEndClient;
import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.support.Await;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedBankProcess;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * Settle as it runs, with its background loops, against the simulated bank: payments clear, cycles
 * of one second close and settle, and the bank's own statements are fetched and compared. It has a
 * database to itself because cycles this short would not fit between other tests' daily ones.
 */
class SettlementEndToEndTest {

    static final Duration PATIENCE = Duration.ofSeconds(20);

    @TempDir static Path directory;
    static IsolatedDatabase database;
    static ConfigurableApplicationContext settle;
    static SimulatedBankProcess bank;
    static RestClient http;
    static EndToEndClient client;
    static long payer;

    @BeforeAll
    static void start() {
        database = IsolatedDatabase.create(2);
        settle = new SpringApplicationBuilder(SettleApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name()),
                "--settle.settlement.cycle-length=1s",
                "--settle.settlement.poll-interval=100ms",
                "--settle.reconciliation.poll-interval=100ms",
                "--settle.resolution.report-deadline=3s",
                "--settle.switch.participants[0].code=SIMA",
                "--settle.switch.participants[0].base-url=http://localhost:1");
        String url = "http://localhost:" + settle.getEnvironment().getProperty("local.server.port");
        bank = new SimulatedBankProcess("SIMA", List.of("B-100"), directory.resolve("bank.jsonl"), url).start();
        settle.getBean(dev.settle.core.paymentswitch.ParticipantRegistry.class).upsert("SIMA", "Simulated bank", bank.url());
        http = RestClient.builder().baseUrl(url).defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        client = new EndToEndClient(http);
        payer = client.openAccount("1000.00");
    }

    @AfterAll
    static void stop() {
        settle.close();
        bank.close();
        database.close();
    }

    @AfterEach
    void everythingAgrees() {
        bank.behave(Map.of());
        assertThat(new InvariantChecker(database.jdbc()).check()).isEmpty();
    }

    @Test
    void whatSettlePaidTheBankIsWhatTheBankCredited() {
        List<String> payments = List.of(pay("10.00"), pay("20.00"), pay("30.50"));
        payments.forEach(payment -> Await.until(PATIENCE, () -> "SETTLED".equals(client.paymentState(payment))));
        payments.forEach(payment -> Await.until(PATIENCE, () -> reconciled(payment)));

        // Another test of this class may have left a payment that is still on its way.
        Await.until(PATIENCE, () -> database.jdbc().sql("SELECT count(*) FROM payment WHERE state <> 'SETTLED'").query(Long.class).single() == 0);
        long paidOut = database.jdbc().sql("""
                SELECT -b.balance FROM account a JOIN account_balance b ON b.account_id = a.id WHERE a.code = 'SETTLEMENT-ZAR'
                """).query(Long.class).single();
        assertThat(paidOut).isEqualTo(bank.balance("B-100"));
    }

    @ParameterizedTest
    @CsvSource({
            "OMIT_LINE,     MISSING_FROM_STATEMENT",
            "REPEAT_LINE,   DUPLICATE_LINE",
            "WRONG_AMOUNT,  AMOUNT_MISMATCH",
            "WRONG_ACCOUNT, WRONG_ACCOUNT"})
    void aWrongStatementRaisesAnExceptionThatAPersonResolves(String fault, String kind) {
        bank.behave(Map.of("statementFault", fault));
        String payment = pay("5.00");
        Await.until(PATIENCE, () -> itemsFor(payment).contains(kind));

        Map<?, ?> exception = exceptions().stream().filter(e -> payment.equals(e.get("paymentId"))).findFirst().orElseThrow();
        assertThat(exception.get("kind")).isEqualTo(kind);
        assertThat(exception.get("paymentAmount")).isEqualTo("5.00");
        assertThat(exception.get("paymentState")).isEqualTo("SETTLED");

        String resolution = "/ops/reconciliation-exceptions/" + exception.get("id") + "/resolution";
        assertThat(post(resolution, Map.of("operator", "thandi"))).as("a reason is required").isEqualTo(422);
        assertThat(post(resolution, Map.of("operator", "thandi", "reason", "bank sent a correction"))).isEqualTo(200);
        assertThat(post(resolution, Map.of("operator", "thandi", "reason", "again"))).isEqualTo(409);
        assertThat(exceptions()).noneMatch(e -> payment.equals(e.get("paymentId")));
        assertThat(client.paymentState(payment)).isEqualTo("SETTLED");
    }

    @Test
    void aPaymentReportedAfterTheCutOffIsMatchedByALaterCycle() {
        bank.behave(Map.of("reportCopies", 0)); // Settle has to ask, which it does after the report deadline
        String payment = pay("3.00");

        Await.until(PATIENCE, () -> reconciled(payment));

        assertThat(itemsFor(payment)).containsExactly("NOT_CLEARED_HERE", "MATCHED");
        assertThat(client.paymentState(payment)).isEqualTo("SETTLED");
    }

    @Test
    void aBookingNobodyAskedForIsRaisedEvenOnAQuietDay() {
        bank.behave(Map.of("statementFault", "INVENT_LINE"));
        Await.until(PATIENCE, () -> exceptions().stream().anyMatch(e -> "UNKNOWN_PAYMENT".equals(e.get("kind"))));
    }

    @Test
    void aStatementThatIsLateIsAskedForUntilItComes() {
        bank.behave(Map.of("statementFault", "UNAVAILABLE"));
        String payment = pay("7.00");
        Await.until(PATIENCE, () -> "SETTLED".equals(client.paymentState(payment)));
        assertThat(itemsFor(payment)).isEmpty();

        bank.behave(Map.of());

        Await.until(PATIENCE, () -> reconciled(payment));
        long cycle = database.jdbc().sql("SELECT settlement_cycle_id FROM payment WHERE id = ?::uuid").param(payment)
                .query(Long.class).single();
        Map<?, ?> shown = http.get().uri("/ops/settlement-cycles/{id}", cycle).retrieve().body(Map.class);
        assertThat(shown.get("status")).isEqualTo("SETTLED");
        assertThat(((List<?>) shown.get("positions"))).hasSize(2);
        assertThat(((List<?>) shown.get("statements"))).singleElement()
                .satisfies(s -> assertThat(((Map<?, ?>) s).get("openExceptions")).isEqualTo(0));
        assertThat(http.get().uri("/ops/settlement-cycles").retrieve().body(List.class)).isNotEmpty();
        assertThat(http.get().uri("/ops/settlement-cycles/0").retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(404);
    }

    private static String pay(String amount) {
        return (String) client.payOffUs(payer, "SIMA", "B-100", "Carol", amount).get("id");
    }

    /**
     * The payment is matched and nothing about it is open. A cut-off can fall between the bank's
     * booking and its report, and the payment is then matched one statement later.
     */
    private static boolean reconciled(String payment) {
        List<String> items = itemsFor(payment);
        return (items.equals(List.of("MATCHED")) || items.equals(List.of("NOT_CLEARED_HERE", "MATCHED")))
                && exceptions().stream().noneMatch(e -> payment.equals(e.get("paymentId")));
    }

    private static List<String> itemsFor(String payment) {
        return database.jdbc().sql("SELECT result FROM reconciliation_item WHERE payment_id = ?::uuid ORDER BY id")
                .param(payment).query(String.class).list();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> exceptions() {
        return http.get().uri("/ops/reconciliation-exceptions").retrieve().body(List.class);
    }

    private static int post(String uri, Map<String, Object> body) {
        return http.post().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity()
                .getStatusCode().value();
    }
}
