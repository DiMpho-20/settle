package dev.settle.core.incoming;

import static dev.settle.core.support.IncomingMessages.expiring;
import static dev.settle.core.support.IncomingMessages.instruction;
import static dev.settle.core.support.IncomingMessages.withAmount;
import static dev.settle.core.support.IncomingMessages.withMessageId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.faults.FaultPoints.Point;
import dev.settle.core.db.TransactionRunner;
import dev.settle.core.incoming.IncomingPayment.State;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.payments.InternalAccounts;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IncomingMessages;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.SimulatedCrashes;
import dev.settle.messages.CreditTransferInstruction;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** What another bank can make Settle do, and that it can do it once. */
@IntegrationTest
@Import(IncomingMessages.class)
class ReceiveInstructionTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @LocalServerPort int port;
    @Autowired ReceiveInstruction receive;
    @Autowired IncomingMessages incoming;
    @Autowired ParticipantRegistry participants;
    @Autowired InternalAccounts internalAccounts;
    @Autowired LedgerFixtures fixtures;
    @Autowired Ledger ledger;
    @Autowired TransactionRunner tx;
    @Autowired SimulatedCrashes crashes;
    @Autowired MutableClock clock;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;

    String bank;
    Account customer;
    RestClient http;

    @BeforeEach
    void setUp() {
        bank = "INC" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        participants.upsert(bank, "Sending bank", "http://localhost:1");
        customer = fixtures.customer(ZAR, 0);
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
    }

    @AfterEach
    void tearDown() {
        crashes.disarm();
        clock.reset();
    }

    @Test
    void anInstructionCreditsTheCustomerAndTheBankOwesTheAmount() {
        CreditTransferInstruction message = message("125.50");

        IncomingPayment payment = incoming.receive(message);

        assertThat(payment.state()).isEqualTo(State.CREDITED);
        assertThat(balance()).isEqualTo(12_550);
        assertThat(owedByBank()).isEqualTo(12_550);
        assertThat(payment.settlementCycleId()).isNotNull();
        assertThat(entryOf(payment)).isEqualTo("INCOMING_CREDITED incoming:" + payment.id());
        assertThat(history(payment)).containsExactly("CREDITED");
        assertThat(payment.report()).satisfies(report -> {
            assertThat(report.originalMessageId()).isEqualTo(message.messageId());
            assertThat(report.originalEndToEndId()).isEqualTo(message.endToEndId());
            assertThat(report.transactionStatus()).hasToString("ACSC");
        });
    }

    @Test
    void theSameMessageAgainGetsTheSameAnswerAndNoMoreMoney() {
        CreditTransferInstruction message = message("10.00");
        ResponseEntity<String> first = post(bank, json.writeValueAsString(message));
        // The bank writes the same again with a new time and expiry.
        CreditTransferInstruction later = expiring(new CreditTransferInstruction(message.messageId(), Instant.now().plusSeconds(60),
                message.endToEndId(), "10.0", message.currency(), message.debtorName(), message.debtorAccount(), message.debtorAgent(),
                message.creditorName(), message.creditorAccount(), message.creditorAgent(), message.remittanceInformation(), null),
                Instant.now().minusSeconds(1));

        ResponseEntity<String> again = post(bank, json.writeValueAsString(later));

        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(again.getBody()).isEqualTo(first.getBody()).contains("\"ACSC\"");
        assertThat(get(message.messageId()).getBody()).isEqualTo(first.getBody());
        assertThat(balance()).isEqualTo(1_000);
    }

    @Test
    void copiesThatArriveTogetherCreditOnce() {
        CreditTransferInstruction message = message("10.00");

        List<IncomingPayment> answers = together(8, i -> message);

        assertThat(answers).extracting(IncomingPayment::id).containsOnly(answers.getFirst().id()).hasSize(8);
        assertThat(balance()).isEqualTo(1_000);
        assertThat(owedByBank()).isEqualTo(1_000);
    }

    /** A bank that lost its memory of the message writes a new one. The reference is still the same payment. */
    @Test
    void oneReferenceInManyMessagesCreditsOnce() {
        CreditTransferInstruction message = message("10.00");

        List<IncomingPayment> answers = together(8, i -> withMessageId(message, message.messageId() + "-" + i));

        assertThat(answers).filteredOn(p -> p.state() == State.CREDITED).hasSize(1);
        assertThat(answers).filteredOn(p -> p.state() == State.REJECTED).hasSize(7)
                .allSatisfy(p -> assertThat(p.reasonCode()).isEqualTo("AM05"));
        assertThat(balance()).isEqualTo(1_000);
    }

    @Test
    void twoBanksCanUseTheSameIds() {
        CreditTransferInstruction message = message("10.00");
        String other = "Z" + bank.substring(1);
        participants.upsert(other, "Other bank", "http://localhost:1");
        incoming.receive(message);

        IncomingPayment second = incoming.receive(new CreditTransferInstruction(message.messageId(), message.creationDateTime(),
                message.endToEndId(), message.amount(), message.currency(), null, null, other, null, message.creditorAccount(),
                "SETTLE", null, null));

        assertThat(second.state()).isEqualTo(State.CREDITED);
        assertThat(balance()).isEqualTo(2_000);
    }

    /** Only the bank knows which of the two it meant, so the first one stands and the other is kept as evidence. */
    @Test
    void otherContentUnderAUsedIdIsRefusedAndKept() {
        CreditTransferInstruction message = message("10.00");
        IncomingPayment payment = incoming.receive(message);
        String other = json.writeValueAsString(withAmount(message, "99.00"));

        assertThat(post(bank, other)).satisfies(answer -> {
            assertThat(answer.getStatusCode().value()).isEqualTo(409);
            assertThat(answer.getBody()).contains("message-id-reused");
        });
        assertThat(post(bank, other).getStatusCode().value()).isEqualTo(409);

        assertThat(balance()).isEqualTo(1_000);
        assertThat(history(payment)).as("the same other content is kept once").containsExactly("CREDITED", "REUSED_ID");
        assertThat(incoming.receive(message).id()).isEqualTo(payment.id());
    }

    @Test
    void whatCannotBeCreditedIsRejectedWithItsReason() {
        Account dollars = fixtures.customer(Currency.getInstance("USD"), 0);
        String own = internalAccounts.settlement(ZAR).value() + "";
        String ownCode = ledger.account(internalAccounts.settlement(ZAR)).code();

        assertRejected("AC01", instruction(bank, "CUST-NOBODY", "1.00", ZAR));
        assertRejected("AC01", instruction(bank, own, "1.00", ZAR));
        assertRejected("AC01", instruction(bank, ownCode, "1.00", ZAR));
        assertRejected("AM03", instruction(bank, dollars.code(), "1.00", ZAR));
        assertRejected("TM01", expiring(message("1.00"), clock.instant().minusMillis(1)));
        assertThat(balance()).isZero();
        assertThat(owedByBank()).isZero();
    }

    @Test
    void anAmountThatTheAccountCannotHoldIsRejected() {
        customer = fixtures.customer(ZAR, Long.MAX_VALUE - 99);

        assertRejected("AM02", message("1.00"));
        assertThat(balance()).isEqualTo(Long.MAX_VALUE - 99);
        assertThat(incoming.receive(message("0.99")).state()).isEqualTo(State.CREDITED);
    }

    /** A rejection is final for its message. The reference is free for a corrected one. */
    @Test
    void aRejectedReferenceCanBeSentAgainInANewMessage() {
        CreditTransferInstruction late = expiring(message("5.00"), clock.instant().minusMillis(1));
        IncomingPayment rejected = incoming.receive(late);

        assertThat(incoming.receive(expiring(late, null)).id()).isEqualTo(rejected.id());
        assertThat(balance()).isZero();

        assertThat(incoming.receive(expiring(withMessageId(late, late.messageId() + "-2"), null)).state()).isEqualTo(State.CREDITED);
        assertThat(balance()).isEqualTo(500);
    }

    @Test
    void theExpiryDecidesToTheInstant() {
        Instant expiry = Instant.parse("2031-03-01T10:00:00Z");
        clock.freezeAt(expiry.minusNanos(1_000));
        assertThat(incoming.receive(expiring(message("1.00"), expiry)).state()).isEqualTo(State.CREDITED);
        clock.freezeAt(expiry);
        assertRejected("TM01", expiring(message("1.00"), expiry));
    }

    /**
     * The bank asks after the expiry while its message is still being decided. "Never received" would make
     * it refund its customer, so the enquiry waits for the decision.
     */
    @Test
    void anEnquiryWaitsForAMessageThatIsBeingDecided() throws Exception {
        CreditTransferInstruction message = message("10.00");
        CountDownLatch credited = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        var receiving = CompletableFuture.runAsync(() -> tx.run(status -> {
            incoming.receive(message);
            credited.countDown();
            await(commit);
            return null;
        }), task -> Thread.ofVirtual().start(task));
        await(credited);

        var enquiry = CompletableFuture.supplyAsync(() -> receive.statusOf(bank, message.messageId()),
                task -> Thread.ofVirtual().start(task));
        Await.until(() -> jdbc.sql("SELECT count(*) FROM pg_locks WHERE NOT granted AND locktype = 'advisory'")
                .query(Long.class).single() > 0);
        assertThat(enquiry).isNotDone();
        commit.countDown();

        receiving.get(10, TimeUnit.SECONDS);
        assertThat(enquiry.get(10, TimeUnit.SECONDS)).hasValueSatisfying(p -> assertThat(p.state()).isEqualTo(State.CREDITED));
    }

    @Test
    void anUnknownMessageIsNamedInThe404() {
        assertThat(get("MSG-NEVER")).satisfies(answer -> {
            assertThat(answer.getStatusCode().value()).isEqualTo(404);
            assertThat(answer.getBody()).contains("MSG-NEVER");
        });
        assertThat(http.get().uri("/participants/NOBANK/instructions/x").retrieve().toEntity(String.class).getBody())
                .as("not to be confused with a message that never arrived").contains("unknown participant").doesNotContain("originalMessageId");
    }

    @Test
    void aCrashBeforeTheCommitLeavesNothingAndTheCopyIsCredited() {
        CreditTransferInstruction message = message("10.00");
        crashes.crashAt(Point.BEFORE_INCOMING_COMMIT);

        assertThatThrownBy(() -> incoming.receive(message)).isInstanceOf(SimulatedCrashes.Crash.class);

        assertThat(receive.statusOf(bank, message.messageId())).isEmpty();
        assertThat(balance()).isZero();
        assertThat(owedByBank()).isZero();

        assertThat(incoming.receive(message).state()).isEqualTo(State.CREDITED);
        assertThat(balance()).isEqualTo(1_000);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "amount":"10.00"          | "amount":"0.00"            | must be positive
            "amount":"10.00"          | "amount":"-1.00"           | positive decimal
            "amount":"10.00"          | "amount":"1e3"             | positive decimal
            "amount":"10.00"          | "amount":"1.001"           | decimal
            "currency":"ZAR"          | "currency":"QQQ"           | unknown currency
            "creditorAgent":"SETTLE"  | "creditorAgent":"SIMA"     | creditorAgent must be SETTLE
            "debtorAgent":"           | "debtorAgent":"X           | debtorAgent must be the bank
            "messageId":"             | "messageId":null,"x":"     | invalid
            """)
    void whatIsNotAnInstructionToSettleIsRefusedAndNotStored(String part, String replacement, String problem) {
        CreditTransferInstruction message = message("10.00");
        String body = json.writeValueAsString(message).replace(part, replacement);
        assertThat(body).isNotEqualTo(json.writeValueAsString(message));

        ResponseEntity<String> answer = post(bank, body);

        assertThat(answer.getStatusCode().value()).isEqualTo(400);
        assertThat(answer.getBody()).contains(problem);
        assertThat(jdbc.sql("SELECT count(*) FROM incoming_payment WHERE participant_code = ?").param(bank).query(Long.class).single())
                .isZero();
    }

    private void assertRejected(String code, CreditTransferInstruction message) {
        IncomingPayment payment = incoming.receive(message);
        assertThat(payment.state()).isEqualTo(State.REJECTED);
        assertThat(payment.reasonCode()).isEqualTo(code);
        assertThat(payment.report().transactionStatus()).hasToString("RJCT");
        assertThat(payment.journalEntryId()).isNull();
        assertThat(history(payment)).containsExactly("REJECTED");
    }

    private List<IncomingPayment> together(int copies, java.util.function.IntFunction<CreditTransferInstruction> message) {
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<IncomingPayment>> senders = new ArrayList<>();
        for (int i = 0; i < copies; i++) {
            CreditTransferInstruction copy = message.apply(i);
            senders.add(CompletableFuture.supplyAsync(() -> {
                await(start);
                return incoming.receive(copy);
            }, task -> Thread.ofVirtual().start(task)));
        }
        start.countDown();
        return senders.stream().map(CompletableFuture::join).toList();
    }

    private CreditTransferInstruction message(String amount) {
        return instruction(bank, customer.code(), amount, ZAR);
    }

    private long balance() {
        return ledger.balance(customer.id()).holderAmount().minorUnits();
    }

    private long owedByBank() {
        return ledger.balance(internalAccounts.dueFrom(bank, ZAR)).ledgerAmount().minorUnits();
    }

    private String entryOf(IncomingPayment payment) {
        return jdbc.sql("SELECT entry_type || ' ' || reference FROM journal_entry WHERE id = ?")
                .param(payment.journalEntryId()).query(String.class).single();
    }

    private List<String> history(IncomingPayment payment) {
        return jdbc.sql("SELECT what FROM incoming_payment_event WHERE incoming_payment_id = ? ORDER BY id")
                .param(payment.id()).query(String.class).list();
    }

    private ResponseEntity<String> post(String code, String body) {
        return http.post().uri("/participants/{code}/instructions", code).contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> get(String messageId) {
        return http.get().uri("/participants/{code}/instructions/{id}", bank, messageId).retrieve().toEntity(String.class);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("waited too long");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
