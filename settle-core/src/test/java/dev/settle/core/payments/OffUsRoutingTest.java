package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Money;
import dev.settle.core.paymentswitch.DeliveryResult.Outcome;
import dev.settle.core.paymentswitch.InstructionLog;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.paymentswitch.StoredInstruction;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.StubParticipant;
import java.time.Duration;
import java.util.Currency;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class OffUsRoutingTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @Autowired PaymentService payments;
    @Autowired OffUsRouter router;
    @Autowired InstructionLog instructions;
    @Autowired ParticipantRegistry participants;
    @Autowired LedgerFixtures fixtures;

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
    void acknowledgedInstructionMovesThePaymentToRouted() {
        Payment payment = submit(2_500);

        Await.until(() -> state(payment) == PaymentState.ROUTED);

        StoredInstruction instruction = instructions.forPayment(payment.id()).orElseThrow();
        assertThat(instruction.participantCode()).isEqualTo(bank.code());
        assertThat(instructions.attempts(instruction.messageId()))
                .singleElement().satisfies(a -> {
                    assertThat(a.outcome()).isEqualTo(Outcome.DELIVERED);
                    assertThat(a.httpStatus()).isEqualTo(202);
                });
        assertThat(bank.received()).singleElement().asString().contains(
                "\"messageId\":\"" + instruction.messageId() + "\"",
                "\"endToEndId\":\"" + payment.id() + "\"",
                "\"amount\":\"25.00\"",
                "\"debtorAgent\":\"SETTLE\"",
                "\"creditorAgent\":\"" + bank.code() + "\"",
                "\"creditorAccount\":\"B-100\"");
    }

    @Test
    void refusedInstructionLeavesThePaymentAcceptedAndRecordsTheAttempt() {
        bank.respondWith(503);
        Payment payment = submit(100);

        Await.until(() -> attemptCount(payment) == 1);

        assertThat(state(payment)).isEqualTo(PaymentState.ACCEPTED);
        var attempt = instructions.attempts(messageId(payment)).getFirst();
        assertThat(attempt.outcome()).isEqualTo(Outcome.HTTP_ERROR);
        assertThat(attempt.httpStatus()).isEqualTo(503);
    }

    @Test
    void resendingReusesTheSameMessageId() {
        bank.respondWith(500);
        Payment payment = submit(100);
        Await.until(() -> attemptCount(payment) == 1);

        bank.respondWith(202);
        var result = router.route(payment.id()).orElseThrow();

        assertThat(result.messageId()).isEqualTo(messageId(payment));
        assertThat(instructions.attempts(messageId(payment))).extracting(a -> a.outcome())
                .containsExactly(Outcome.HTTP_ERROR, Outcome.DELIVERED);
        assertThat(bank.received()).hasSize(2).allSatisfy(body ->
                assertThat(body).contains("\"messageId\":\"" + result.messageId() + "\""));
        assertThat(state(payment)).isEqualTo(PaymentState.ROUTED);
    }

    @Test
    void slowParticipantIsRecordedAsATimeout() {
        bank.delay(3_000);
        Payment payment = submit(100);

        Await.until(Duration.ofSeconds(10), () -> attemptCount(payment) == 1);

        assertThat(instructions.attempts(messageId(payment)).getFirst().outcome()).isEqualTo(Outcome.TIMEOUT);
        assertThat(state(payment)).isEqualTo(PaymentState.ACCEPTED);
    }

    @Test
    void unreachableParticipantIsAConnectionError() {
        bank.close();
        Payment payment = submit(100);

        Await.until(() -> attemptCount(payment) == 1);

        assertThat(instructions.attempts(messageId(payment)).getFirst().outcome()).isEqualTo(Outcome.CONNECTION_ERROR);
        assertThat(state(payment)).isEqualTo(PaymentState.ACCEPTED);
    }

    @Test
    void routingIgnoresPaymentsThatAreNotAccepted() {
        Payment payment = submit(100);
        Await.until(() -> state(payment) == PaymentState.ROUTED);

        assertThat(router.route(payment.id())).isEmpty();
        assertThat(bank.received()).hasSize(1);
    }

    @Test
    void rejectedPaymentIsNeverRouted() throws InterruptedException {
        Account poor = fixtures.customer(ZAR, 10);
        Payment payment = payments.submit(SubmitPayment.offUs(poor.id(),
                new Beneficiary(bank.code(), "B-100", "Bob"), Money.of(11, ZAR), null));

        Thread.sleep(200);
        assertThat(payment.state()).isEqualTo(PaymentState.REJECTED);
        assertThat(instructions.forPayment(payment.id())).isEmpty();
        assertThat(bank.received()).isEmpty();
    }

    private Payment submit(long amount) {
        Account alice = fixtures.customer(ZAR, 10_000);
        return payments.submit(SubmitPayment.offUs(alice.id(), new Beneficiary(bank.code(), "B-100", "Bob"),
                Money.of(amount, ZAR), "invoice"));
    }

    private PaymentState state(Payment payment) {
        return payments.find(payment.id()).orElseThrow().state();
    }

    private java.util.UUID messageId(Payment payment) {
        return instructions.forPayment(payment.id()).orElseThrow().messageId();
    }

    private int attemptCount(Payment payment) {
        return instructions.forPayment(payment.id()).map(i -> instructions.attempts(i.messageId()).size()).orElse(0);
    }
}
