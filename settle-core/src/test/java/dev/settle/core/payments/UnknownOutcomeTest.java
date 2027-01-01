package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.Money;
import dev.settle.core.observability.PaymentContext;
import dev.settle.core.outbox.Outbox;
import dev.settle.core.paymentswitch.EnquiryResult.Outcome;
import dev.settle.core.paymentswitch.InstructionLog;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.paymentswitch.StoredInstruction;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.StubParticipant;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** How a payment gets into UNKNOWN and what may, and may not, get it out. */
@IntegrationTest
class UnknownOutcomeTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    /** Past the default instruction lifetime (20s) plus clock skew margin (5s). */
    static final Duration PAST_EXPIRY = Duration.ofSeconds(26);

    @Autowired PaymentService payments;
    @Autowired PaymentRepository repository;
    @Autowired InternalAccounts internalAccounts;
    @Autowired Outbox outbox;
    @Autowired Ledger ledger;
    @Autowired TransactionRunner tx;
    @Autowired PaymentResolver resolver;
    @Autowired StatusReportHandler reports;
    @Autowired InstructionLog instructions;
    @Autowired ParticipantRegistry participants;
    @Autowired UnresolvedPayments unresolved;
    @Autowired LedgerFixtures fixtures;
    @Autowired MutableClock clock;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;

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
        bank.close();
        clock.reset();
    }

    @Test
    void noAnswerNeverReversesHoweverLongItLasts() {
        Payment payment = unacknowledged();

        for (int i = 0; i < 10; i++) {
            clock.advance(Duration.ofHours(1));
            sweep();
        }

        assertThat(state(payment)).isEqualTo(PaymentState.UNKNOWN);
        assertThat(enquiries(payment)).hasSize(10).containsOnly(Outcome.HTTP_ERROR);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED");
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);
    }

    /** The headers say 404, which with its body would be evidence. Without the body it is not. */
    @Test
    @Timeout(30)
    void halfAnAnswerNeverReversesEvenAfterTheInstructionExpired() {
        Payment payment = unacknowledged();
        bank.neverReceivedAnything().stall(StubParticipant.Stall.SILENT);
        clock.advance(PAST_EXPIRY);

        sweep();

        assertThat(state(payment)).isEqualTo(PaymentState.UNKNOWN);
        assertThat(enquiries(payment)).containsExactly(Outcome.TIMEOUT);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);

        bank.stall(StubParticipant.Stall.NONE);
        clock.advance(PAST_EXPIRY);
        sweep();
        assertThat(state(payment)).as("the whole answer is evidence").isEqualTo(PaymentState.REVERSED);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(10_000);
    }

    @Test
    void enquiryThatFindsTheCreditClearsThePayment() {
        Payment payment = unacknowledged();
        answer(payment, TransactionStatus.ACSC, null, "RPT-" + UUID.randomUUID());

        sweep();

        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "CLEARED");
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_CLEARED");
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);
    }

    @Test
    void enquiryThatFindsARejectionReversesThePayment() {
        Payment payment = unacknowledged();
        answer(payment, TransactionStatus.RJCT, "AC01", "RPT-" + UUID.randomUUID());

        sweep();

        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "REVERSED");
        assertThat(payments.find(payment.id()).orElseThrow().rejectionReason()).isEqualTo("AC01");
        assertThat(fixtures.holderBalance(alice)).isEqualTo(10_000);
    }

    @Test
    void theReportAndTheEnquiryAnswerAreOneMessageAndApplyOnce() {
        Payment payment = unacknowledged();
        String reportId = "RPT-" + UUID.randomUUID();
        PaymentStatusReport report = answer(payment, TransactionStatus.ACSC, null, reportId);
        sweep();

        var late = reports.handle(bank.code(), report, "{}");

        assertThat(late.result()).isEqualTo(StatusReportHandler.Result.DUPLICATE);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_CLEARED");
        assertThat(jdbc.sql("SELECT outcome FROM inbound_message WHERE payment_id = ?").param(payment.id())
                .query(String.class).list()).containsExactly("APPLIED");
    }

    @Test
    void notReceivedReversesOnlyAfterTheInstructionCanNoLongerArrive() {
        Payment payment = unacknowledged();
        bank.neverReceivedAnything();

        sweep();
        assertThat(state(payment)).as("the instruction may still be on its way").isEqualTo(PaymentState.UNKNOWN);
        clock.advance(Duration.ofSeconds(22));
        sweep();
        assertThat(state(payment)).as("expired, but within the clock skew margin").isEqualTo(PaymentState.UNKNOWN);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);

        clock.advance(PAST_EXPIRY);
        sweep();
        sweep();

        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "REVERSED");
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_REVERSED");
        assertThat(payments.find(payment.id()).orElseThrow().rejectionReason()).isEqualTo("NOT_RECEIVED");
        assertThat(fixtures.holderBalance(alice)).isEqualTo(10_000);
        assertThat(jdbc.sql("SELECT count(*) FROM reversal WHERE payment_id = ?").param(payment.id())
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void theRefundDoesNotWaitOutALongEnquiryDelay() {
        Payment payment = unacknowledged();
        bank.neverReceivedAnything();
        for (int seconds : new int[] {0, 4, 7, 12}) { // delays are 3s, 6s, 12s, then 24s
            clock.advance(Duration.ofSeconds(seconds));
            sweep();
        }
        assertThat(state(payment)).isEqualTo(PaymentState.UNKNOWN);

        clock.advance(Duration.ofSeconds(3)); // 26s in all: just past expiry and margin
        sweep();

        assertThat(state(payment)).isEqualTo(PaymentState.REVERSED);
    }

    @Test
    void anyOther404IsNotEvidence() {
        Payment payment = unacknowledged();
        bank.answerEnquiries(404, id -> "{\"status\":404,\"error\":\"Not Found\"}");
        clock.advance(PAST_EXPIRY);

        sweep();

        assertThat(state(payment)).isEqualTo(PaymentState.UNKNOWN);
        assertThat(enquiries(payment)).containsExactly(Outcome.INVALID_ANSWER);
    }

    /** Valid JSON that says nothing. */
    @ParameterizedTest
    @ValueSource(ints = {200, 404})
    void theAnswerNullIsNotEvidence(int status) {
        Payment payment = unacknowledged();
        bank.answerEnquiries(status, id -> "null");
        clock.advance(PAST_EXPIRY);

        sweep();

        assertThat(state(payment)).isEqualTo(PaymentState.UNKNOWN);
        assertThat(enquiries(payment)).containsExactly(Outcome.INVALID_ANSWER);
    }

    @Test
    void anAnswerAboutAnotherInstructionIsNotEvidence() {
        Payment payment = unacknowledged();
        bank.answerEnquiries(200, id -> json.writeValueAsString(new PaymentStatusReport("RPT-" + UUID.randomUUID(),
                Instant.now(), UUID.randomUUID().toString(), "other", TransactionStatus.ACSC, null, null)));

        sweep();

        assertThat(state(payment)).isEqualTo(PaymentState.UNKNOWN);
        assertThat(enquiries(payment)).containsExactly(Outcome.INVALID_ANSWER);
    }

    @Test
    void aBankThatAcknowledgedAndThenDeniesIsLeftForAPerson() {
        Payment payment = acknowledged();
        bank.neverReceivedAnything();
        clock.advance(Duration.ofMinutes(5));

        sweep();

        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "ROUTED", "UNKNOWN");
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);
        assertThat(find(payment).explanation()).contains("needs a person");
    }

    @Test
    void aBankThatReportedPendingAndThenDeniesIsLeftForAPerson() {
        Payment payment = unacknowledged();
        PaymentStatusReport pending = answer(payment, TransactionStatus.PDNG, null, "RPT-" + UUID.randomUUID());
        reports.handle(bank.code(), pending, "{}");
        bank.neverReceivedAnything();
        clock.advance(Duration.ofMinutes(5));

        sweep();

        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "ROUTED", "UNKNOWN");
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);
    }

    @Test
    void acknowledgedPaymentWithoutAReportIsEnquiredAboutAfterTheDeadline() {
        Payment payment = acknowledged();
        answer(payment, TransactionStatus.ACSC, null, "RPT-" + UUID.randomUUID());

        sweep();
        assertThat(state(payment)).as("before the deadline").isEqualTo(PaymentState.ROUTED);
        clock.advance(Duration.ofSeconds(31));
        sweep();

        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "ROUTED", "UNKNOWN", "CLEARED");
    }

    @Test
    void stillProcessingGoesBackToRoutedAndIsAskedAgainLater() {
        Payment payment = unacknowledged();
        answer(payment, TransactionStatus.PDNG, null, "RPT-" + UUID.randomUUID());
        sweep();
        assertThat(state(payment)).isEqualTo(PaymentState.ROUTED);

        sweep();
        assertThat(bank.enquiries()).as("waits for the report first").hasSize(1);
        answer(payment, TransactionStatus.ACSC, null, "RPT-" + UUID.randomUUID());
        clock.advance(Duration.ofSeconds(31));
        sweep();

        assertThat(transitions(payment))
                .containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "ROUTED", "UNKNOWN", "CLEARED");
    }

    @Test
    void enquiriesBackOff() {
        Payment payment = unacknowledged();
        sweep();
        sweep();
        assertThat(enquiries(payment)).as("not due again yet").hasSize(1);

        clock.advance(Duration.ofSeconds(4)); // first delay is 3s
        sweep();
        clock.advance(Duration.ofSeconds(4)); // second is 6s
        sweep();

        assertThat(enquiries(payment)).hasSize(2);
    }

    @Test
    void concurrentSweepsReverseOnce() throws Exception {
        List<Payment> all = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            all.add(unacknowledged());
        }
        bank.neverReceivedAnything();
        clock.advance(PAST_EXPIRY);

        List<Future<Integer>> sweeps = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 4; i++) {
                sweeps.add(pool.submit(resolver::sweep));
            }
        }
        for (Future<Integer> s : sweeps) {
            s.get();
        }
        sweep();

        assertThat(all).allSatisfy(p -> {
            assertThat(state(p)).isEqualTo(PaymentState.REVERSED);
            assertThat(enquiries(p)).as("each payment is claimed by one sweep").hasSize(1);
        });
        assertThat(fixtures.holderBalance(alice)).isEqualTo(10_000);
    }

    @Test
    void crashWhileSendingLeavesAnUnknownOutcomeThatIsResolved() {
        Payment payment = acceptedWithoutDeliveryOutcome(true);
        bank.neverReceivedAnything();
        assertThat(state(payment)).isEqualTo(PaymentState.ACCEPTED);

        clock.advance(Duration.ofSeconds(31));
        sweep();

        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "REVERSED");
    }

    @Test
    void paymentThatWasNeverSentStaysAcceptedButVisible() {
        Payment payment = acceptedWithoutDeliveryOutcome(false);
        clock.advance(Duration.ofMinutes(10));

        sweep();

        assertThat(state(payment)).isEqualTo(PaymentState.ACCEPTED);
        assertThat(find(payment).explanation()).contains("not sent yet");
    }

    @Test
    void instructionWithoutAnExpiryIsNeverReversedForNotBeingReceived() {
        Payment payment = acceptedWithoutDeliveryOutcome(false);
        jdbc.sql("""
                INSERT INTO payment_instruction (message_id, payment_id, participant_code, payload)
                VALUES (?, ?, ?, '{}')
                """).params(UUID.randomUUID(), payment.id(), bank.code()).update();
        bank.neverReceivedAnything();
        clock.advance(Duration.ofDays(1));

        sweep();

        assertThat(state(payment)).isEqualTo(PaymentState.UNKNOWN);
    }

    @Test
    void theDatabaseRefusesAnInFlightPaymentThatNobodyWillCheck() {
        Payment payment = unacknowledged();
        assertThatThrownBy(() ->
                jdbc.sql("UPDATE payment SET next_check_at = NULL WHERE id = ?").param(payment.id()).update())
                .hasMessageContaining("payment_in_flight_has_next_check");
    }

    private void sweep() {
        while (resolver.sweep() > 0) {
            // Other tests leave in-flight payments in the shared database; clear every due batch.
        }
    }

    private Payment submit() {
        return payments.submit(SubmitPayment.offUs(alice.id(), new Beneficiary(bank.code(), "B-100", "Bob"),
                Money.of(1_000, ZAR), "invoice"));
    }

    /** PostgreSQL cannot store NUL, so text with it has to be refused before anything is written. */
    @Test
    void anAnswerWithNulInItsTextCountsAsUnreadable() {
        Payment payment = unacknowledged();
        String messageId = instructions.forPayment(payment.id()).orElseThrow().messageId().toString();
        bank.answerEnquiries(200, id -> """
                {"messageId": "RPT-%s", "originalMessageId": "%s", "originalEndToEndId": "%s",
                 "transactionStatus": "RJCT", "statusReason": "AC04", "additionalInformation": "closed\\u0000"}
                """.formatted(UUID.randomUUID(), messageId, payment.id()));

        clock.advance(Duration.ofSeconds(1));
        resolver.sweep();

        assertThat(enquiries(payment)).containsExactly(Outcome.INVALID_ANSWER);
        assertThat(state(payment)).isEqualTo(PaymentState.UNKNOWN);
    }

    @Test
    void anErrorPageWithNulIsStillRecorded() {
        Payment payment = unacknowledged();
        bank.answerEnquiries(500, id -> "broken\0page");

        clock.advance(Duration.ofSeconds(1));
        resolver.sweep();

        assertThat(enquiries(payment)).containsExactly(Outcome.HTTP_ERROR);
    }

    private Payment unacknowledged() {
        bank.respondWith(500);
        Payment payment = submit();
        Await.until(() -> state(payment) == PaymentState.UNKNOWN);
        return payment;
    }

    private Payment acknowledged() {
        bank.respondWith(202);
        Payment payment = submit();
        Await.until(() -> state(payment) == PaymentState.ROUTED);
        return payment;
    }

    /**
     * The state a crash between accepting and routing leaves behind: the accepting transaction, as
     * PaymentService commits it, with or without a stored instruction and no delivery outcome.
     * The relay does not run in these tests.
     */
    private Payment acceptedWithoutDeliveryOutcome(boolean instructionStored) {
        UUID id = UUID.randomUUID();
        SubmitPayment command = SubmitPayment.offUs(alice.id(), new Beneficiary(bank.code(), "B-100", "Bob"),
                Money.of(1_000, ZAR), "invoice");
        tx.run(status -> {
            repository.insert(id, command, new PaymentContext.Origin("test", null));
            var entry = ledger.post(JournalEntryRequest.builder("PAYMENT_ACCEPTED", ZAR)
                    .reference(PaymentRepository.reference(id))
                    .debit(alice.id(), 1_000)
                    .credit(internalAccounts.inTransit(ZAR), 1_000)
                    .build());
            outbox.append(id, clock.instant());
            return repository.transition(id, PaymentState.RECEIVED, PaymentState.ACCEPTED, "funds moved to in-transit",
                    entry, null, clock.instant().plusSeconds(30));
        });
        if (instructionStored) {
            instructions.storeOnce(new StoredInstruction(UUID.randomUUID(), id, bank.code(), "{}",
                    clock.instant().plusSeconds(20)));
        }
        return payments.find(id).orElseThrow();
    }

    private PaymentStatusReport answer(Payment payment, TransactionStatus status, String reason, String reportId) {
        PaymentStatusReport report = new PaymentStatusReport(reportId, Instant.now(),
                instructions.forPayment(payment.id()).orElseThrow().messageId().toString(), payment.id().toString(),
                status, reason, null);
        bank.answerEnquiries(200, id -> json.writeValueAsString(report));
        return report;
    }

    private UnresolvedPayment find(Payment payment) {
        return unresolved.olderThan(Duration.ZERO, 10_000).stream()
                .filter(u -> u.payment().id().equals(payment.id())).findFirst().orElseThrow();
    }

    private PaymentState state(Payment payment) {
        return payments.find(payment.id()).orElseThrow().state();
    }

    private List<Outcome> enquiries(Payment payment) {
        return instructions.enquiries(instructions.forPayment(payment.id()).orElseThrow().messageId());
    }

    private List<String> entryTypes(Payment payment) {
        return jdbc.sql("SELECT entry_type FROM journal_entry WHERE reference = ? ORDER BY id")
                .param("payment:" + payment.id()).query(String.class).list();
    }

    private List<String> transitions(Payment payment) {
        return jdbc.sql("SELECT to_state FROM payment_transition WHERE payment_id = ? ORDER BY id")
                .param(payment.id()).query(String.class).list();
    }
}
