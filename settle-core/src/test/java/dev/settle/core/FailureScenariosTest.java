package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.api.EndToEndClient;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedBankProcess;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

/**
 * Settle against a bank that misbehaves, over HTTP and with the relay and resolver running. Each
 * test compares both sides: what Settle's ledger says and what the bank actually credited.
 * Deadlines are shortened to keep the tests fast.
 */
@IntegrationTest
@TestPropertySource(properties = {
        PostgresTestcontainer.OWN_DATABASE, // it reads lists that hold at most 100 items
        "settle.resolution.enabled=true",
        "settle.outbox.enabled=true",
        "settle.outbox.poll-interval=50ms",
        "settle.outbox.claim-lease=800ms",
        "settle.outbox.first-retry-delay=200ms",
        "settle.outbox.max-retry-delay=400ms",
        "settle.switch.request-timeout=400ms",
        "settle.resolution.sweep-interval=50ms",
        "settle.resolution.instruction-lifetime=1500ms",
        "settle.resolution.clock-skew-margin=400ms",
        "settle.resolution.report-deadline=700ms",
        "settle.resolution.first-enquiry-delay=100ms",
        "settle.resolution.max-enquiry-delay=300ms"})
@DirtiesContext // stops the background loops before other tests run
class FailureScenariosTest {

    static final AtomicInteger BANKS = new AtomicInteger();
    static final String ACCOUNT = "F-1";

    @LocalServerPort
    int port;

    @Autowired
    ParticipantRegistry participants;

    @Autowired
    JdbcClient jdbc;

    @TempDir
    Path directory;

    String code;
    SimulatedBankProcess bank;
    EndToEndClient settle;
    long alice;

    @BeforeEach
    void setUp() {
        code = "SIMF" + BANKS.incrementAndGet();
        bank = new SimulatedBankProcess(code, List.of(ACCOUNT), directory.resolve("bank.jsonl"),
                "http://localhost:" + port);
        startBank();
        settle = new EndToEndClient(RestClient.create("http://localhost:" + port));
        alice = settle.openAccount("100.00");
    }

    @AfterEach
    void tearDown() {
        bank.close();
    }

    @Test
    void timeoutButThePaymentSucceeded() {
        bank.behave(Map.of("instructionFault", "WITHHOLD_ACK", "holdMillis", 1_000, "reportCopies", 0));

        String payment = pay("25.00");

        awaitState(payment, "CLEARED");
        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "CLEARED");
        assertPaidOnce(payment);
    }

    /**
     * The bank pays, sends the status and half of the acknowledgement, and then nothing for far
     * longer than the test. Only a limit on the whole exchange ends such a call.
     */
    @Test
    void answerThatStopsHalfwayIsNoAnswerAndHoldsNothingUp() {
        bank.behave(Map.of("instructionFault", "STALL_ANSWER", "holdMillis", 60_000, "reportCopies", 0));
        try (var other = new SimulatedBankProcess(code + "B", List.of("O-1"), null, "http://localhost:" + port).start()) {
            participants.upsert(code + "B", "Another bank", other.url());

            String payment = pay("25.00");
            Await.until(() -> bank.balance(ACCOUNT) == 2_500);
            String unrelated = (String) settle.payOffUs(settle.openAccount("10.00"), code + "B", "O-1", "Carol", "10.00")
                    .get("id");

            awaitState(unrelated, "CLEARED");
            awaitState(payment, "CLEARED");
            assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "CLEARED");
            assertThat(deliveries(payment)).as("a 202 without its body is not a delivery").isNotEmpty().containsOnly("TIMEOUT");
            assertThat(enquiries(payment)).contains("ANSWERED");
            quiet();
            assertPaidOnce(payment);
        }
    }

    @Test
    void lostInstructionIsResentAndPaidOnce() {
        bank.behave(Map.of("instructionFault", "LOSE", "holdMillis", 1_000));
        String payment = pay("25.00");
        awaitState(payment, "UNKNOWN");

        bank.behave(Map.of());

        awaitState(payment, "CLEARED");
        assertThat(deliveries(payment)).startsWith("TIMEOUT");
        assertPaidOnce(payment);
        Await.until(() -> outboxStatus(payment).equals("DELIVERED"));
    }

    @Test
    void timeoutAndThePaymentNeverArrived() {
        bank.behave(Map.of("instructionFault", "LOSE", "holdMillis", 1_000));

        String payment = pay("25.00");

        awaitState(payment, "UNKNOWN");
        assertThat(settle.balance(alice)).as("no refund on a timeout").isEqualTo("75.00");
        awaitState(payment, "REVERSED");
        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "REVERSED");
        assertRefundedOnce(payment);
        assertThat(outboxStatus(payment)).isEqualTo("DEAD");
        assertThat(ops("/ops/dead-letters")).anySatisfy(row -> assertThat(row)
                .containsEntry("paymentId", payment).containsEntry("paymentState", "REVERSED"));
    }

    @Test
    void instructionThatArrivesAfterEnquiriesSaidItHadNotIsPaidNotRefunded() {
        // In transit for 1s: the first enquiries say "never received", then it arrives in time.
        bank.behave(Map.of("instructionFault", "ARRIVE_LATE", "holdMillis", 1_000, "reportCopies", 0));

        String payment = pay("25.00");

        awaitState(payment, "CLEARED");
        assertThat(enquiries(payment)).startsWith("NOT_RECEIVED").endsWith("ANSWERED");
        assertPaidOnce(payment);
    }

    @Test
    void instructionThatArrivesAfterTheRefundIsRefusedByTheBank() {
        bank.behave(Map.of("instructionFault", "ARRIVE_LATE", "holdMillis", 2_800));

        String payment = pay("25.00");

        awaitState(payment, "REVERSED");
        // The bank gets the instruction at last, refuses it as expired and says so.
        Await.until(() -> !inboundOutcomes(payment).isEmpty());
        assertThat(inboundOutcomes(payment)).containsExactly("IGNORED");
        assertRefundedOnce(payment);
    }

    @Test
    void duplicateReportsHaveOneEffect() {
        bank.behave(Map.of("reportCopies", 5));

        String payment = pay("25.00");

        awaitState(payment, "CLEARED");
        quiet();
        assertThat(inboundOutcomes(payment)).containsExactly("APPLIED");
        assertPaidOnce(payment);
    }

    @Test
    void interimReportThatArrivesAfterTheFinalOneIsIgnored() {
        bank.behave(Map.of("processingMillis", 100, "reorderReports", true));

        String payment = pay("25.00");

        awaitState(payment, "CLEARED");
        Await.until(() -> inboundOutcomes(payment).size() == 2);
        assertThat(inboundOutcomes(payment)).containsExactly("APPLIED", "IGNORED");
        assertPaidOnce(payment);
    }

    @Test
    void contradictoryReportChangesNothingAndIsShownToOperators() {
        bank.behave(Map.of("contradictReport", true));

        String payment = pay("25.00");

        awaitState(payment, "CLEARED");
        Await.until(() -> inboundOutcomes(payment).size() == 2);
        assertThat(inboundOutcomes(payment)).containsExactly("APPLIED", "CONFLICT");
        assertPaidOnce(payment);
        assertThat(ops("/ops/conflicting-reports")).anySatisfy(row -> assertThat(row)
                .containsEntry("paymentId", payment).containsEntry("reportedStatus", "RJCT"));
    }

    @Test
    void slowBankIsWaitedForAndAskedAgain() {
        bank.behave(Map.of("processingMillis", 2_500, "reportCopies", 0));

        String payment = pay("25.00");

        awaitState(payment, "CLEARED");
        assertThat(transitions(payment)).startsWith("RECEIVED", "ACCEPTED", "ROUTED", "UNKNOWN", "ROUTED", "UNKNOWN")
                .endsWith("CLEARED");
        assertPaidOnce(payment);
    }

    @Test
    void rejectionIsRefundedOnce() {
        bank.behave(Map.of("rejectReason", "NARR", "reportCopies", 3));

        String payment = pay("25.00");

        awaitState(payment, "REVERSED");
        quiet();
        assertRefundedOnce(payment);
    }

    @Test
    void bankThatCrashesAfterCreditingIsFoundToHavePaidOnceItIsBack() {
        bank.behave(Map.of("instructionFault", "CRASH_AFTER_PROCESSING"));

        String payment = pay("25.00");

        awaitState(payment, "UNKNOWN");
        Await.until(() -> !bank.isRunning());
        stayUnknownPastExpiry(payment);

        startBank();

        awaitState(payment, "CLEARED");
        assertPaidOnce(payment);
    }

    @Test
    void bankThatCrashesBeforeProcessingLeadsToOneRefundOnceItIsBack() {
        bank.behave(Map.of("instructionFault", "CRASH_BEFORE_PROCESSING"));

        String payment = pay("25.00");

        awaitState(payment, "UNKNOWN");
        Await.until(() -> !bank.isRunning());
        stayUnknownPastExpiry(payment);

        startBank();

        awaitState(payment, "REVERSED");
        assertRefundedOnce(payment);
    }

    @Test
    void unresolvedPaymentIsVisibleWhileTheBankDoesNotAnswer() {
        bank.behave(Map.of("instructionFault", "LOSE", "holdMillis", 500, "enquiriesUnavailable", true));

        String payment = pay("25.00");
        awaitState(payment, "UNKNOWN");
        stayUnknownPastExpiry(payment);

        assertThat(ops("/ops/unresolved-payments?olderThanSeconds=1")).anySatisfy(row -> assertThat(row)
                .containsEntry("paymentId", payment)
                .containsEntry("state", "UNKNOWN")
                .containsEntry("delivery", "TIMEOUT")
                .containsEntry("lastEnquiry", "HTTP_ERROR")
                .containsEntry("explanation", "the beneficiary bank does not answer enquiries"));

        bank.behave(Map.of());
        awaitState(payment, "REVERSED");
        assertThat(ops("/ops/unresolved-payments?olderThanSeconds=0"))
                .noneSatisfy(row -> assertThat(row).containsEntry("paymentId", payment));
    }

    private void startBank() {
        bank.start();
        participants.upsert(code, "Misbehaving bank", bank.url());
    }

    private String pay(String amount) {
        return (String) settle.payOffUs(alice, code, ACCOUNT, "Bob", amount).get("id");
    }

    private void awaitState(String payment, String state) {
        Await.until(Duration.ofSeconds(15), () -> state.equals(settle.paymentState(payment)));
    }

    /** With no answer from the bank, even an expired instruction is no reason to refund. */
    private void stayUnknownPastExpiry(String payment) {
        sleep(2_500);
        assertThat(settle.paymentState(payment)).isEqualTo("UNKNOWN");
        assertThat(settle.balance(alice)).isEqualTo("75.00");
    }

    /** Long enough for every scheduled report to have been delivered. */
    private static void quiet() {
        sleep(500);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void assertPaidOnce(String payment) {
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_CLEARED");
        assertThat(settle.balance(alice)).isEqualTo("75.00");
        assertThat(bank.balance(ACCOUNT)).isEqualTo(2_500);
        assertThat(dueTo()).isEqualTo(2_500);
    }

    private void assertRefundedOnce(String payment) {
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_REVERSED");
        assertThat(settle.balance(alice)).isEqualTo("100.00");
        assertThat(bank.balance(ACCOUNT)).isZero();
        assertThat(dueTo()).isZero();
    }

    private long dueTo() {
        return jdbc.sql("""
                        SELECT coalesce(-sum(b.balance), 0) FROM account a JOIN account_balance b ON b.account_id = a.id
                         WHERE a.code = ?
                        """).param("DUE-TO-" + code + "-ZAR").query(Long.class).single();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> ops(String path) {
        return RestClient.create("http://localhost:" + port).get().uri(path).retrieve().body(List.class);
    }

    private List<String> transitions(String payment) {
        return strings("SELECT to_state FROM payment_transition WHERE payment_id = ?::uuid ORDER BY id", payment);
    }

    private List<String> entryTypes(String payment) {
        return strings("SELECT entry_type FROM journal_entry WHERE reference = 'payment:' || ? ORDER BY id", payment);
    }

    private List<String> inboundOutcomes(String payment) {
        return strings("SELECT outcome FROM inbound_message WHERE payment_id = ?::uuid ORDER BY received_at", payment);
    }

    private String outboxStatus(String payment) {
        return strings("SELECT status FROM outbox_event WHERE payment_id = ?::uuid", payment).getFirst();
    }

    private List<String> deliveries(String payment) {
        return attempts(payment, "INSTRUCTION");
    }

    private List<String> enquiries(String payment) {
        return attempts(payment, "ENQUIRY");
    }

    private List<String> attempts(String payment, String kind) {
        return strings("""
                SELECT a.outcome FROM payment_attempt a JOIN payment_instruction i ON i.message_id = a.message_id
                 WHERE i.payment_id = ?::uuid AND a.kind = '%s' ORDER BY a.id
                """.formatted(kind), payment);
    }

    private List<String> strings(String sql, String payment) {
        return jdbc.sql(sql).param(payment).query(String.class).list();
    }
}
