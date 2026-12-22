package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.faults.FaultPoints.Point;
import dev.settle.core.idempotency.IdempotencyService;
import dev.settle.core.idempotency.StoredResponse;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Money;
import dev.settle.core.outbox.Outbox;
import dev.settle.core.outbox.OutboxEvent.Status;
import dev.settle.core.paymentswitch.InstructionLog;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.SimulatedCrashes;
import dev.settle.core.support.StubParticipant;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * M1, M2 and P1 when Settle stops between two steps. Each test crashes at one point, then lets a
 * relay carry on as it would after a restart, and checks that nothing was lost or done twice.
 */
@IntegrationTest
class CrashBetweenStepsTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    /** Longer than the default claim lease (5s), well within the instruction lifetime (20s). */
    static final Duration PAST_LEASE = Duration.ofSeconds(6);

    @Autowired PaymentService payments;
    @Autowired InstructionRelay relay;
    @Autowired StatusReportHandler reports;
    @Autowired IdempotencyService idempotency;
    @Autowired Outbox outbox;
    @Autowired InstructionLog instructions;
    @Autowired ParticipantRegistry participants;
    @Autowired LedgerFixtures fixtures;
    @Autowired SimulatedCrashes crashes;
    @Autowired MutableClock clock;
    @Autowired JdbcClient jdbc;

    StubParticipant bank;
    Account alice;

    @BeforeEach
    void setUp() {
        clock.reset();
        bank = StubParticipant.start();
        participants.upsert(bank.code(), "Stub bank", bank.baseUrl());
        alice = fixtures.customer(ZAR, 10_000);
    }

    @AfterEach
    void tearDown() {
        crashes.disarm();
        bank.close();
        clock.reset();
    }

    @Test
    void crashBeforeTheAcceptingCommitLeavesNothingAndTheClientsRetryPaysOnce() {
        String key = UUID.randomUUID().toString();
        crashes.crashAt(Point.BEFORE_ACCEPT_COMMIT);

        assertThatThrownBy(() -> submitWithKey(key)).isInstanceOf(SimulatedCrashes.Crash.class);
        relay.poll();
        assertThat(paymentsOfAlice()).isZero();
        assertThat(fixtures.holderBalance(alice)).isEqualTo(10_000);
        assertThat(bank.received()).isEmpty();

        submitWithKey(key);
        submitWithKey(key);

        Await.until(() -> !bank.received().isEmpty());
        assertThat(paymentsOfAlice()).isEqualTo(1);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);
    }

    @Test
    void crashRightAfterTheCommitIsMadeUpForByTheRelay() {
        Payment payment = submitAndCrashAt(Point.AFTER_ACCEPT_COMMIT);
        assertThat(bank.received()).isEmpty();
        assertThat(status(payment)).isEqualTo(Status.PENDING);

        drain();

        assertDeliveredOnce(payment, 1);
    }

    @Test
    void anOutageLongerThanAnInstructionLivesStillDeliversWhatWasNeverSent() {
        Payment payment = submitAndCrashAt(Point.AFTER_ACCEPT_COMMIT);

        clock.advance(Duration.ofHours(3));
        drain();

        assertDeliveredOnce(payment, 1);
    }

    @Test
    void crashWithTheClaimHeldDelaysTheEventButDoesNotLoseIt() {
        Payment payment = submitAndCrashAt(Point.BEFORE_SEND);

        drain();
        assertThat(bank.received()).as("the claim is still leased").isEmpty();
        clock.advance(PAST_LEASE);
        drain();

        assertDeliveredOnce(payment, 1);
    }

    @Test
    void crashAfterTheBankAnsweredSendsAgainUnderTheSameMessageId() {
        Payment payment = submitAndCrashAt(Point.AFTER_SEND);
        assertThat(bank.received()).hasSize(1);
        assertThat(state(payment)).isEqualTo(PaymentState.ACCEPTED);

        clock.advance(PAST_LEASE);
        drain();

        assertDeliveredOnce(payment, 2);
        assertThat(bank.received().get(0)).as("byte for byte the same instruction").isEqualTo(bank.received().get(1));
    }

    @Test
    void crashAfterTheAttemptWasRecordedDoesNotSendAgain() {
        Payment payment = submitAndCrashAt(Point.AFTER_ATTEMPT_RECORDED);
        assertThat(state(payment)).isEqualTo(PaymentState.ACCEPTED);

        clock.advance(PAST_LEASE);
        drain();

        assertDeliveredOnce(payment, 1);
    }

    @Test
    void crashWhileApplyingAReportUndoesAllOfItAndTheRedeliveryAppliesOnce() {
        Payment payment = submit();
        Await.until(() -> state(payment) == PaymentState.ROUTED);
        PaymentStatusReport report = new PaymentStatusReport("RPT-" + UUID.randomUUID(), Instant.now(),
                messageId(payment), payment.id().toString(), TransactionStatus.ACSC, null, null);
        crashes.crashAt(Point.BEFORE_REPORT_COMMIT);

        assertThatThrownBy(() -> reports.handle(bank.code(), report, "{}")).isInstanceOf(SimulatedCrashes.Crash.class);
        assertThat(state(payment)).isEqualTo(PaymentState.ROUTED);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED");

        assertThat(reports.handle(bank.code(), report, "{}").result()).isEqualTo(StatusReportHandler.Result.APPLIED);
        assertThat(reports.handle(bank.code(), report, "{}").result()).isEqualTo(StatusReportHandler.Result.DUPLICATE);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_CLEARED");
    }

    private Payment submitAndCrashAt(Point point) {
        crashes.crashAt(point);
        Payment payment = submit();
        Await.until(crashes::happened);
        return payment;
    }

    private Payment submit() {
        return payments.submit(command());
    }

    private void submitWithKey(String key) {
        idempotency.execute("crash-test", key, command().fingerprint(),
                () -> StoredResponse.of(202, "{}", submit().id().toString()));
    }

    private SubmitPayment command() {
        return SubmitPayment.offUs(alice.id(), new Beneficiary(bank.code(), "B-100", "Bob"), Money.of(1_000, ZAR), null);
    }

    private void drain() {
        while (relay.poll() > 0) {
            // Other tests leave events in the shared database; clear every due batch.
        }
    }

    private void assertDeliveredOnce(Payment payment, int sends) {
        assertThat(state(payment)).isEqualTo(PaymentState.ROUTED);
        assertThat(status(payment)).isEqualTo(Status.DELIVERED);
        assertThat(bank.received()).hasSize(sends)
                .allSatisfy(body -> assertThat(body).contains("\"messageId\":\"" + messageId(payment) + "\""));
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED");
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);
    }

    private long paymentsOfAlice() {
        return jdbc.sql("SELECT count(*) FROM payment WHERE payer_account_id = ?").param(alice.id().value())
                .query(Long.class).single();
    }

    private Status status(Payment payment) {
        return outbox.forPayment(payment.id()).orElseThrow().status();
    }

    private PaymentState state(Payment payment) {
        return payments.find(payment.id()).orElseThrow().state();
    }

    private String messageId(Payment payment) {
        return instructions.forPayment(payment.id()).orElseThrow().messageId().toString();
    }

    private List<String> entryTypes(Payment payment) {
        return jdbc.sql("SELECT entry_type FROM journal_entry WHERE reference = ? ORDER BY id")
                .param("payment:" + payment.id()).query(String.class).list();
    }
}
