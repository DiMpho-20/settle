package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.StatusReportHandler.Handled;
import dev.settle.core.payments.StatusReportHandler.Result;
import dev.settle.core.paymentswitch.InstructionLog;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.StubParticipant;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.StatusReason;
import dev.settle.messages.TransactionStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class StatusReportTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @Autowired PaymentService payments;
    @Autowired StatusReportHandler handler;
    @Autowired InstructionLog instructions;
    @Autowired ParticipantRegistry participants;
    @Autowired InternalAccounts internalAccounts;
    @Autowired LedgerFixtures fixtures;
    @Autowired Ledger ledger;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;

    StubParticipant bank;

    @BeforeEach
    void startBank() {
        bank = StubParticipant.start();
        participants.upsert(bank.code(), "Stub bank", bank.baseUrl());
    }

    @AfterEach
    void stopBank() {
        bank.close();
    }

    @Test
    void acceptanceClearsThePaymentIntoDueToParticipant() {
        Account alice = fixtures.customer(ZAR, 10_000);
        long inTransitBefore = balance(internalAccounts.inTransit(ZAR));
        Payment payment = routed(alice, 2_500);

        Handled handled = handle(acsc(payment));

        assertThat(handled.result()).isEqualTo(Result.APPLIED);
        assertThat(handled.paymentState()).isEqualTo(PaymentState.CLEARED);
        assertThat(state(payment)).isEqualTo(PaymentState.CLEARED);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(7_500);
        assertThat(balance(internalAccounts.inTransit(ZAR))).isEqualTo(inTransitBefore);
        assertThat(-balance(internalAccounts.dueTo(bank.code(), ZAR))).isEqualTo(2_500);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_CLEARED");
    }

    @Test
    void rejectionReversesTheFundsToThePayer() {
        Account alice = fixtures.customer(ZAR, 10_000);
        long inTransitBefore = balance(internalAccounts.inTransit(ZAR));
        Payment payment = routed(alice, 2_500);

        Handled handled = handle(rjct(payment, StatusReason.INCORRECT_ACCOUNT_NUMBER));

        assertThat(handled.paymentState()).isEqualTo(PaymentState.REVERSED);
        Payment reversed = payments.find(payment.id()).orElseThrow();
        assertThat(reversed.state()).isEqualTo(PaymentState.REVERSED);
        assertThat(reversed.rejectionReason()).isEqualTo("AC01");
        assertThat(fixtures.holderBalance(alice)).isEqualTo(10_000);
        assertThat(balance(internalAccounts.inTransit(ZAR))).isEqualTo(inTransitBefore);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_REVERSED");
        var link = jdbc.sql("""
                        SELECT o.entry_type AS original, r.entry_type AS reversing, v.reason
                          FROM reversal v
                          JOIN journal_entry o ON o.id = v.original_entry_id
                          JOIN journal_entry r ON r.id = v.reversing_entry_id
                         WHERE v.payment_id = ?
                        """).param(payment.id()).query().singleRow();
        assertThat(link).containsEntry("original", "PAYMENT_ACCEPTED").containsEntry("reversing", "PAYMENT_REVERSED");
        assertThat((String) link.get("reason")).startsWith("AC01");
    }

    @Test
    void redeliveredReportHasNoSecondEffect() {
        Account alice = fixtures.customer(ZAR, 10_000);
        Payment payment = routed(alice, 1_000);
        PaymentStatusReport report = acsc(payment);

        Handled first = handle(report);
        Handled second = handle(report);

        assertThat(first.result()).isEqualTo(Result.APPLIED);
        assertThat(second.result()).isEqualTo(Result.DUPLICATE);
        assertThat(second.paymentState()).isEqualTo(PaymentState.CLEARED);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_CLEARED");
        assertThat(-balance(internalAccounts.dueTo(bank.code(), ZAR))).isEqualTo(1_000);
    }

    @Test
    void concurrentDeliveriesOfOneReportApplyOnce() throws Exception {
        Account alice = fixtures.customer(ZAR, 10_000);
        Payment payment = routed(alice, 1_000);
        PaymentStatusReport report = acsc(payment);

        CountDownLatch start = new CountDownLatch(1);
        List<Future<Handled>> results = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return handle(report);
                }));
            }
            start.countDown();
        }

        List<Result> outcomes = new ArrayList<>();
        for (Future<Handled> f : results) {
            outcomes.add(f.get().result());
        }
        assertThat(outcomes).filteredOn(r -> r == Result.APPLIED).hasSize(1);
        assertThat(outcomes).filteredOn(r -> r == Result.DUPLICATE).hasSize(9);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_CLEARED");
    }

    @Test
    void reportThatOvertakesTheAcknowledgementRecordsRoutedThenCleared() {
        bank.delay(1_000);
        Payment payment = submit(fixtures.customer(ZAR, 10_000), 1_000);
        Await.until(() -> !bank.received().isEmpty());
        assertThat(state(payment)).isEqualTo(PaymentState.ACCEPTED);

        handle(acsc(payment));
        Await.until(() -> !instructions.attempts(instructions.forPayment(payment.id()).orElseThrow().messageId()).isEmpty());

        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "ROUTED", "CLEARED");
    }

    @Test
    void reportForAnUnknownOutcomeResolvesIt() {
        bank.respondWith(500);
        Payment payment = submit(fixtures.customer(ZAR, 10_000), 1_000);
        Await.until(() -> state(payment) == PaymentState.UNKNOWN);

        handle(acsc(payment));

        assertThat(transitions(payment)).containsExactly("RECEIVED", "ACCEPTED", "UNKNOWN", "CLEARED");
    }

    @Test
    void contradictoryReportAfterAFinalOutcomeChangesNothingAndIsFlagged() {
        Account alice = fixtures.customer(ZAR, 10_000);
        Payment payment = routed(alice, 1_000);
        handle(acsc(payment));

        Handled late = handle(rjct(payment, StatusReason.NARRATIVE));

        assertThat(late.result()).isEqualTo(Result.CONFLICT);
        assertThat(late.detail()).contains("CLEARED");
        assertThat(state(payment)).isEqualTo(PaymentState.CLEARED);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_CLEARED");
        assertThat(inboundOutcome(late)).isEqualTo("CONFLICT");
    }

    @Test
    void lateReportThatAgreesWithTheFinalOutcomeIsIgnored() {
        Payment payment = routed(fixtures.customer(ZAR, 10_000), 1_000);
        handle(acsc(payment));

        assertThat(handle(acsc(payment)).result()).isEqualTo(Result.IGNORED);
        assertThat(handle(report(payment, TransactionStatus.PDNG, null)).result()).isEqualTo(Result.IGNORED);
        assertThat(state(payment)).isEqualTo(PaymentState.CLEARED);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED", "PAYMENT_CLEARED");
    }

    @Test
    void pendingReportMovesNoMoneyAndDoesNotEndThePayment() {
        Account alice = fixtures.customer(ZAR, 10_000);
        Payment payment = routed(alice, 1_000);

        Handled handled = handle(report(payment, TransactionStatus.PDNG, null));

        assertThat(handled.result()).isEqualTo(Result.APPLIED);
        assertThat(state(payment)).isEqualTo(PaymentState.ROUTED);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(9_000);
        assertThat(entryTypes(payment)).containsExactly("PAYMENT_ACCEPTED");
    }

    @Test
    void reportForAnUnknownInstructionIsRecordedAsUnmatched() {
        PaymentStatusReport report = new PaymentStatusReport("RPT-" + UUID.randomUUID(), Instant.now(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), TransactionStatus.ACSC, null, null);

        Handled handled = handler.handle(bank.code(), report, "{}");

        assertThat(handled.result()).isEqualTo(Result.UNMATCHED);
        assertThat(jdbc.sql("SELECT outcome FROM inbound_message WHERE message_id = ?")
                .param(report.messageId()).query(String.class).single()).isEqualTo("UNMATCHED");
    }

    @Test
    void aBankCannotReportOnAnotherBanksInstruction() {
        Account alice = fixtures.customer(ZAR, 10_000);
        Payment payment = routed(alice, 1_000);
        try (StubParticipant other = StubParticipant.start()) {
            participants.upsert(other.code(), "Other", other.baseUrl());

            Handled handled = handler.handle(other.code(), acsc(payment), "{}");

            assertThat(handled.result()).isEqualTo(Result.UNMATCHED);
            assertThat(state(payment)).isEqualTo(PaymentState.ROUTED);
        }
    }

    /** R-16. Two banks choose their message ids independently, so the same id twice says nothing. */
    @Test
    void twoBanksMayUseTheSameMessageId() {
        Payment first = routed(fixtures.customer(ZAR, 10_000), 1_000);
        PaymentStatusReport report = acsc(first);
        try (StubParticipant other = StubParticipant.start()) {
            participants.upsert(other.code(), "Other", other.baseUrl());
            Payment second = payments.submit(SubmitPayment.offUs(fixtures.customer(ZAR, 10_000).id(),
                    new Beneficiary(other.code(), "B-100", "Bob"), Money.of(2_000, ZAR), null));
            Await.until(() -> state(second) == PaymentState.ROUTED);

            assertThat(receive(bank.code(), report).result()).isEqualTo(Result.APPLIED);
            assertThat(receive(other.code(), withId(report.messageId(), acsc(second))).result()).isEqualTo(Result.APPLIED);

            assertThat(state(first)).isEqualTo(PaymentState.CLEARED);
            assertThat(state(second)).isEqualTo(PaymentState.CLEARED);
        }
    }

    /** The id says "you have this already", the content says something new. Settle cannot tell which is wrong. */
    @Test
    void anIdUsedAgainForOtherContentIsAConflictAndMovesNothing() {
        Payment first = routed(fixtures.customer(ZAR, 10_000), 1_000);
        Account alice = fixtures.customer(ZAR, 10_000);
        Payment second = routed(alice, 2_500);
        PaymentStatusReport original = acsc(first);
        receive(bank.code(), original);

        PaymentStatusReport reused = withId(original.messageId(), rjct(second, StatusReason.NARRATIVE));
        Handled handled = receive(bank.code(), reused);

        assertThat(handled.result()).isEqualTo(Result.CONFLICT);
        assertThat(handled.paymentId()).isEqualTo(second.id());
        assertThat(handled.detail()).contains("id of an earlier report", "ACSC", first.id().toString());
        assertThat(state(second)).as("not refunded on a doubtful report").isEqualTo(PaymentState.ROUTED);
        assertThat(fixtures.holderBalance(alice)).isEqualTo(7_500);
        assertThat(inboundOutcome(handled)).isEqualTo("CONFLICT");

        assertThat(receive(bank.code(), reused).result()).as("sent again: one conflict is enough").isEqualTo(Result.DUPLICATE);
        assertThat(receive(bank.code(), original).result()).isEqualTo(Result.DUPLICATE);
        assertThat(messagesWithId(original.messageId())).isEqualTo(2);

        assertThat(receive(bank.code(), rjct(second, StatusReason.NARRATIVE)).result()).as("with an id of its own")
                .isEqualTo(Result.APPLIED);
        assertThat(state(second)).isEqualTo(PaymentState.REVERSED);
    }

    /** The same report, written again: another time and an extra field say nothing new about the payment. */
    @Test
    void aReportWrittenAgainIsStillADuplicate() {
        Payment payment = routed(fixtures.customer(ZAR, 10_000), 1_000);
        PaymentStatusReport report = acsc(payment);
        receive(bank.code(), report);

        var again = new PaymentStatusReport(report.messageId(), report.creationDateTime().plusSeconds(60), report.originalMessageId(),
                report.originalEndToEndId(), report.transactionStatus(), null, "sent again");

        assertThat(receive(bank.code(), again).result()).isEqualTo(Result.DUPLICATE);
        assertThat(messagesWithId(report.messageId())).isEqualTo(1);
    }

    @Test
    void anIdUsedForManyReportsAtOnceAppliesOnlyOne() throws Exception {
        List<Payment> routed = java.util.stream.IntStream.range(0, 4)
                .mapToObj(i -> routed(fixtures.customer(ZAR, 10_000), 1_000)).toList();
        List<Future<Handled>> results = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Payment payment : routed) {
                results.add(pool.submit(() -> receive(bank.code(), withId("RPT-SHARED-" + routed.getFirst().id(), acsc(payment)))));
            }
        }
        List<Result> outcomes = new ArrayList<>();
        for (Future<Handled> result : results) {
            outcomes.add(result.get().result());
        }

        assertThat(outcomes).containsExactlyInAnyOrder(Result.APPLIED, Result.CONFLICT, Result.CONFLICT, Result.CONFLICT);
        assertThat(routed).filteredOn(payment -> state(payment) == PaymentState.CLEARED).hasSize(1);
        routed.stream().filter(payment -> state(payment) == PaymentState.ROUTED).forEach(payment -> handle(acsc(payment)));
    }

    /** The message id names one payment and the payment reference another. */
    @Test
    void aReportThatNamesTwoPaymentsIsAConflictAndMovesNothing() {
        Payment payment = routed(fixtures.customer(ZAR, 10_000), 1_000);
        PaymentStatusReport report = acsc(payment);
        String other = UUID.randomUUID().toString();
        var mixed = new PaymentStatusReport(report.messageId(), report.creationDateTime(), report.originalMessageId(), other,
                report.transactionStatus(), null, null);

        Handled handled = receive(bank.code(), mixed);

        assertThat(handled.result()).isEqualTo(Result.CONFLICT);
        assertThat(handled.detail()).contains(other);
        assertThat(state(payment)).isEqualTo(PaymentState.ROUTED);
        handle(acsc(payment));
        assertThat(state(payment)).isEqualTo(PaymentState.CLEARED);
    }

    private Handled receive(String bankCode, PaymentStatusReport report) {
        return handler.handle(bankCode, report, json.writeValueAsString(report));
    }

    private static PaymentStatusReport withId(String messageId, PaymentStatusReport report) {
        return new PaymentStatusReport(messageId, report.creationDateTime(), report.originalMessageId(), report.originalEndToEndId(),
                report.transactionStatus(), report.statusReason(), report.additionalInformation());
    }

    private long messagesWithId(String messageId) {
        return jdbc.sql("SELECT count(*) FROM inbound_message WHERE message_id = ?").param(messageId).query(Long.class).single();
    }

    private Handled handle(PaymentStatusReport report) {
        return handler.handle(bank.code(), report, "{}");
    }

    private Payment submit(Account payer, long amount) {
        return payments.submit(SubmitPayment.offUs(payer.id(), new Beneficiary(bank.code(), "B-100", "Bob"),
                Money.of(amount, ZAR), "invoice"));
    }

    private Payment routed(Account payer, long amount) {
        Payment payment = submit(payer, amount);
        Await.until(() -> state(payment) == PaymentState.ROUTED);
        return payment;
    }

    private PaymentStatusReport acsc(Payment payment) {
        return report(payment, TransactionStatus.ACSC, null);
    }

    private PaymentStatusReport rjct(Payment payment, String reason) {
        return report(payment, TransactionStatus.RJCT, reason);
    }

    private PaymentStatusReport report(Payment payment, TransactionStatus status, String reason) {
        String messageId = instructions.forPayment(payment.id()).orElseThrow().messageId().toString();
        return new PaymentStatusReport("RPT-" + UUID.randomUUID(), Instant.now(), messageId, payment.id().toString(),
                status, reason, reason == null ? null : "simulated");
    }

    private PaymentState state(Payment payment) {
        return payments.find(payment.id()).orElseThrow().state();
    }

    private long balance(dev.settle.core.ledger.AccountId account) {
        return ledger.balance(account).ledgerAmount().minorUnits();
    }

    private List<String> entryTypes(Payment payment) {
        return jdbc.sql("SELECT entry_type FROM journal_entry WHERE reference = ? ORDER BY id")
                .param("payment:" + payment.id()).query(String.class).list();
    }

    private List<String> transitions(Payment payment) {
        return jdbc.sql("SELECT to_state FROM payment_transition WHERE payment_id = ? ORDER BY id")
                .param(payment.id()).query(String.class).list();
    }

    private String inboundOutcome(Handled handled) {
        return jdbc.sql("SELECT outcome FROM inbound_message WHERE payment_id = ? ORDER BY received_at DESC, message_id LIMIT 1")
                .param(handled.paymentId()).query(String.class).single();
    }
}
