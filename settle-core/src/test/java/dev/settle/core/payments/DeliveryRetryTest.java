package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Money;
import dev.settle.core.outbox.Outbox;
import dev.settle.core.outbox.OutboxEvent;
import dev.settle.core.outbox.OutboxEvent.Status;
import dev.settle.core.payments.OperatorAction.Justification;
import dev.settle.core.payments.PaymentRepairs.Resolution;
import dev.settle.core.paymentswitch.InstructionLog;
import dev.settle.core.paymentswitch.ParticipantRegistry;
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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Retries, dead letters and what an operator may do about them (M1, V2). */
@IntegrationTest
class DeliveryRetryTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final Justification BY = new Justification("thandi", "confirmed with the bank by phone");

    @Autowired PaymentService payments;
    @Autowired InstructionRelay relay;
    @Autowired PaymentResolver resolver;
    @Autowired PaymentRepairs repairs;
    @Autowired StatusReportHandler reports;
    @Autowired Outbox outbox;
    @Autowired InstructionLog instructions;
    @Autowired ParticipantRegistry participants;
    @Autowired TransactionRunner tx;
    @Autowired LedgerFixtures fixtures;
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
        participants.upsert(bank.code(), "Stub bank", bank.baseUrl());
        bank.close();
        clock.reset();
    }

    @Test
    void failedSendIsRetriedWithDelaysUntilTheBankTakesIt() {
        Payment payment = failedOnce();
        poll();
        assertThat(bank.received()).as("the first retry waits 1s").hasSize(1);

        clock.advance(Duration.ofMillis(1_100));
        poll();
        assertThat(bank.received()).hasSize(2);
        clock.advance(Duration.ofMillis(1_100));
        poll();
        assertThat(bank.received()).as("the second waits 2s").hasSize(2);
        bank.respondWith(202);
        clock.advance(Duration.ofMillis(1_100));
        poll();

        assertThat(bank.received()).hasSize(3).containsOnly(bank.received().getFirst());
        assertThat(event(payment).status()).isEqualTo(Status.DELIVERED);
        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "ROUTED");
    }

    @Test
    void retriesStopWhenAReportShowsTheBankHasIt() {
        Payment payment = failedOnce();
        report(payment, TransactionStatus.ACSC);

        clock.advance(Duration.ofSeconds(2));
        poll();

        assertThat(bank.received()).hasSize(1);
        assertThat(event(payment).status()).isEqualTo(Status.DELIVERED);
        assertThat(state(payment)).isEqualTo(PaymentState.CLEARED);
    }

    @Test
    void anExpiredInstructionIsNeverSentAndItsPaymentIsRefundedByEnquiry() {
        Payment payment = failedOnce();
        bank.respondWith(202).neverReceivedAnything();

        clock.advance(Duration.ofSeconds(26));
        poll();
        assertThat(bank.received()).hasSize(1);
        assertThat(event(payment).status()).isEqualTo(Status.DEAD);
        assertThat(event(payment).lastError()).contains("expired");
        while (resolver.sweep() > 0) { }

        assertThat(state(payment)).isEqualTo(PaymentState.REVERSED);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(10_000);
    }

    @Test
    void aBankThatKeepsFailingEndsInADeadLetterBeforeExpiry() {
        Payment payment = failedOnce();

        for (int i = 0; i < 10 && event(payment).status() == Status.PENDING; i++) {
            clock.advance(Duration.ofSeconds(5));
            poll();
        }

        assertThat(event(payment).status()).isEqualTo(Status.DEAD);
        assertThat(repairs.deadLetters(100)).anySatisfy(letter -> {
            assertThat(letter.event().paymentId()).isEqualTo(payment.id());
            assertThat(letter.paymentState()).isEqualTo(PaymentState.UNKNOWN);
        });
        assertThatThrownBy(() -> {
            clock.advance(Duration.ofSeconds(20));
            repairs.retryDelivery(event(payment).id(), BY);
        }).isInstanceOf(RepairNotAllowedException.class).hasMessageContaining("expired");
    }

    @Test
    void anInstructionThatCannotBeBuiltBecomesADeadLetterThatAnOperatorCanRetry() {
        Payment payment = neverSendable();
        assertThat(event(payment).status()).isEqualTo(Status.DEAD);
        assertThat(state(payment)).as("nothing was sent, so nothing is unknown").isEqualTo(PaymentState.ACCEPTED);
        assertThat(event(payment).attempts()).isEqualTo(10);

        participants.upsert(bank.code(), "Stub bank", bank.baseUrl());
        OutboxEvent revived = repairs.retryDelivery(event(payment).id(), BY).orElseThrow();
        assertThat(revived.status()).isEqualTo(Status.PENDING);
        poll();

        assertThat(event(payment).status()).isEqualTo(Status.DELIVERED);
        assertThat(state(payment)).isEqualTo(PaymentState.ROUTED);
        assertThat(repairs.actionsOn(payment.id())).singleElement().satisfies(action -> {
            assertThat(action.action()).isEqualTo(OperatorAction.Type.RETRY_DELIVERY);
            assertThat(action.operator()).isEqualTo("thandi");
        });
        assertThatThrownBy(() -> repairs.retryDelivery(event(payment).id(), BY)).isInstanceOf(RepairNotAllowedException.class);
        assertThat(repairs.actionsOn(payment.id())).as("a refused action is not recorded as done").hasSize(1);
    }

    /** F-24. It could be sent again but never refunded, although no bank had ever heard of it. */
    @Test
    void aPaymentThatWasNeverSentCanBeRefundedAtOnceAndIsNeverSentAfterwards() {
        Payment payment = neverSendable();
        assertThatThrownBy(() -> repairs.resolve(payment.id(), Resolution.CLEARED, BY))
                .as("no bank can have paid it").isInstanceOf(RepairNotAllowedException.class);

        repairs.resolve(payment.id(), Resolution.REVERSED, BY);

        assertThat(state(payment)).isEqualTo(PaymentState.REVERSED);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(10_000);
        assertThatThrownBy(() -> repairs.retryDelivery(event(payment).id(), BY)).isInstanceOf(RepairNotAllowedException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO payment_instruction (message_id, payment_id, participant_code, payload)
                        VALUES (gen_random_uuid(), ?, ?, '{}')
                        """).params(payment.id(), bank.code()).update())
                .as("a relay that was slow to notice cannot send it either").hasMessageContaining("no instruction may be written");
    }

    @Test
    void aPaymentThatIsStillBeingSentCannotBeRefunded() {
        var pending = new AtomicReference<Payment>();
        tx.run(status -> {
            pending.set(submit());
            participants.upsert(bank.code(), "Stub bank", "http://not a url");
            return null;
        });
        Payment payment = pending.get();

        assertThatThrownBy(() -> repairs.resolve(payment.id(), Resolution.REVERSED, BY))
                .isInstanceOf(RepairNotAllowedException.class).hasMessageContaining("ACCEPTED");
    }

    @Test
    void concurrentRelaysSendEachEventOnce() throws Exception {
        List<Payment> all = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            all.add(failedOnce());
        }
        bank.respondWith(202);
        clock.advance(Duration.ofSeconds(2));

        List<Future<Integer>> polls = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 5; i++) {
                polls.add(pool.submit(relay::poll));
            }
        }
        for (Future<Integer> p : polls) {
            p.get();
        }
        poll();

        assertThat(bank.received()).as("one failed and one successful send each").hasSize(16);
        assertThat(all).allSatisfy(p -> assertThat(event(p).attempts()).isEqualTo(2));
    }

    @Test
    void anEventBeingClaimedIsSkippedNotWaitedFor() throws Exception {
        Payment payment = failedOnce();
        clock.advance(Duration.ofSeconds(2));
        try (var other = Executors.newSingleThreadExecutor()) {
            tx.run(status -> {
                assertThat(outbox.claimFor(payment.id(), clock.instant())).isPresent();
                // This claim is not committed yet, so the event still looks due to everyone else.
                var rival = other.submit(() -> tx.run(s -> outbox.claimFor(payment.id(), clock.instant())));
                assertThat(rival).succeedsWithin(Duration.ofSeconds(3)).isEqualTo(Optional.empty());
                return null;
            });
        }
        assertThat(event(payment).attempts()).isEqualTo(2);
    }

    @Test
    void aRelayThatLostItsClaimCannotRecordAResult() {
        Payment payment = failedOnce();
        clock.advance(Duration.ofSeconds(2));
        OutboxEvent slow = claim(payment);
        clock.advance(Duration.ofSeconds(6));
        OutboxEvent current = claim(payment);

        assertThat(tx.<Boolean>run(s -> outbox.dead(slow, clock.instant(), "too late"))).isFalse();
        assertThat(tx.<Boolean>run(s -> outbox.delivered(current, clock.instant()))).isTrue();
        assertThat(event(payment).status()).isEqualTo(Status.DELIVERED);
    }

    @Test
    void anOperatorSettlesAPaymentWhoseBankContradictsItself() {
        Payment payment = contradicted();

        Payment resolved = repairs.resolve(payment.id(), Resolution.REVERSED, BY).orElseThrow();

        assertThat(resolved.state()).isEqualTo(PaymentState.REVERSED);
        assertThat(resolved.rejectionReason()).isEqualTo("OPERATOR");
        assertThat(fixtures.holderBalance(alice)).isEqualTo(10_000);
        assertThat(repairs.actionsOn(payment.id())).extracting(OperatorAction::action)
                .containsExactly(OperatorAction.Type.REVERSE);
        assertThatThrownBy(() -> repairs.resolve(payment.id(), Resolution.CLEARED, BY))
                .isInstanceOf(RepairNotAllowedException.class);
        assertThat(report(payment, TransactionStatus.ACSC)).as("still caught if the operator was wrong")
                .isEqualTo(StatusReportHandler.Result.CONFLICT);
    }

    @Test
    void anOperatorCanAlsoClearIt() {
        Payment payment = contradicted();

        repairs.resolve(payment.id(), Resolution.CLEARED, BY);

        assertThat(state(payment)).isEqualTo(PaymentState.CLEARED);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);
    }

    @Test
    void anOperatorCannotRefundWhileTheInstructionCanStillArrive() {
        Payment payment = failedOnce();

        assertThatThrownBy(() -> repairs.resolve(payment.id(), Resolution.REVERSED, BY))
                .isInstanceOf(RepairNotAllowedException.class).hasMessageContaining("can still arrive");

        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);
        assertThat(repairs.actionsOn(payment.id())).isEmpty();
    }

    @Test
    void aConflictIsReviewedOnce() {
        Payment payment = failedOnce();
        report(payment, TransactionStatus.ACSC);
        String conflicting = "RPT-" + UUID.randomUUID();
        report(payment, TransactionStatus.RJCT, conflicting);

        repairs.reviewConflict(conflicting, BY);

        assertThat(repairs.conflicts(100)).anySatisfy(c -> {
            assertThat(c.report().messageId()).isEqualTo(conflicting);
            assertThat(c.review().operator()).isEqualTo("thandi");
        });
        assertThatThrownBy(() -> repairs.reviewConflict(conflicting, BY)).isInstanceOf(RepairNotAllowedException.class);
        assertThat(repairs.reviewConflict("RPT-unknown", BY)).isEmpty();
        assertThat(state(payment)).isEqualTo(PaymentState.CLEARED);
    }

    /** R-16. Two reports can share an id, so a review has to say which one it is about. */
    @Test
    void aReviewOfAnIdThatWasUsedTwiceNamesTheReport() {
        Payment first = failedOnce();
        Payment second = failedOnce();
        report(first, TransactionStatus.ACSC);
        String shared = "RPT-" + UUID.randomUUID();
        report(first, TransactionStatus.RJCT, shared);
        String instruction = instructions.forPayment(second.id()).orElseThrow().messageId().toString();
        assertThat(reports.handle(bank.code(), new PaymentStatusReport(shared, Instant.now(), instruction, second.id().toString(),
                TransactionStatus.ACSC, null, null), "{\"other\":true}").result()).isEqualTo(StatusReportHandler.Result.CONFLICT);

        assertThatThrownBy(() -> repairs.reviewConflict(shared, BY)).isInstanceOf(RepairNotAllowedException.class)
                .hasMessageContaining("reportId");
        List<Long> ids = repairs.conflicts(100).stream().filter(c -> c.report().messageId().equals(shared))
                .map(c -> c.report().id()).toList();
        assertThat(ids).hasSize(2);
        for (long id : ids) {
            repairs.reviewConflict(shared, id, BY);
        }

        assertThat(repairs.conflicts(100)).filteredOn(c -> c.report().messageId().equals(shared))
                .hasSize(2).allSatisfy(c -> assertThat(c.review()).isNotNull());
        assertThat(repairs.actionsOn(first.id())).hasSize(1);
        assertThat(repairs.actionsOn(second.id())).hasSize(1);
        assertThat(repairs.reviewConflict("RPT-other", ids.getFirst(), BY)).as("the two have to agree").isEmpty();
    }

    @Test
    void theDatabaseRefusesAnAcceptedPaymentWithoutAnEvent() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> tx.run(s -> {
            jdbc.sql("""
                            INSERT INTO payment (id, state, payer_account_id, creditor_agent, creditor_account, amount, currency)
                            VALUES (?, 'RECEIVED', ?, ?, 'B-1', 100, 'ZAR')
                            """).params(id, alice.id().value(), bank.code()).update();
            return jdbc.sql("UPDATE payment SET state = 'ACCEPTED', next_check_at = now() WHERE id = ?").param(id).update();
        }))
                .hasStackTraceContaining("accepted without an outbox event");
    }

    @Test
    void operatorActionsCannotBeRewritten() {
        Payment payment = contradicted();
        repairs.resolve(payment.id(), Resolution.CLEARED, BY);

        assertThatThrownBy(() -> jdbc.sql("UPDATE operator_action SET operator = 'someone else' WHERE payment_id = ?")
                .param(payment.id()).update()).hasStackTraceContaining("permission denied");
    }

    private Payment submit() {
        return payments.submit(SubmitPayment.offUs(alice.id(), new Beneficiary(bank.code(), "B-100", "Bob"),
                Money.of(1_000, ZAR), null));
    }

    private Payment failedOnce() {
        bank.respondWith(503);
        Payment payment = submit();
        Await.until(() -> state(payment) == PaymentState.UNKNOWN);
        return payment;
    }

    /** Acknowledged, then denied: Settle refuses to choose between the bank's two statements. */
    private Payment contradicted() {
        Payment payment = submit();
        Await.until(() -> state(payment) == PaymentState.ROUTED);
        bank.neverReceivedAnything();
        clock.advance(Duration.ofMinutes(5));
        while (resolver.sweep() > 0) { }
        assertThat(state(payment)).isEqualTo(PaymentState.UNKNOWN);
        return payment;
    }

    /** Every attempt fails before anything is stored or sent, because the bank's address is unusable. */
    private Payment neverSendable() {
        var broken = new AtomicReference<Payment>();
        tx.run(status -> {
            broken.set(submit());
            // Takes effect with the payment, so even the first attempt sees it.
            participants.upsert(bank.code(), "Stub bank", "http://not a url");
            return null;
        });
        Payment payment = broken.get();
        for (int i = 0; i < 20 && event(payment).status() == Status.PENDING; i++) {
            clock.advance(Duration.ofSeconds(6));
            poll();
        }
        return payment;
    }

    private void poll() {
        while (relay.poll() > 0) {
            // Other tests leave events in the shared database; clear every due batch.
        }
    }

    private OutboxEvent claim(Payment payment) {
        return tx.run(s -> outbox.claimFor(payment.id(), clock.instant())).orElseThrow();
    }

    private StatusReportHandler.Result report(Payment payment, TransactionStatus status) {
        return report(payment, status, "RPT-" + UUID.randomUUID());
    }

    private StatusReportHandler.Result report(Payment payment, TransactionStatus status, String id) {
        String instruction = instructions.forPayment(payment.id()).orElseThrow().messageId().toString();
        return reports.handle(bank.code(), new PaymentStatusReport(id, Instant.now(), instruction,
                payment.id().toString(), status, status == TransactionStatus.RJCT ? "NARR" : null, null), "{}").result();
    }

    private OutboxEvent event(Payment payment) {
        return outbox.forPayment(payment.id()).orElseThrow();
    }

    private PaymentState state(Payment payment) {
        return payments.find(payment.id()).orElseThrow().state();
    }

    private List<String> transitions(Payment payment) {
        return jdbc.sql("SELECT to_state FROM payment_transition WHERE payment_id = ? ORDER BY id")
                .param(payment.id()).query(String.class).list();
    }
}
