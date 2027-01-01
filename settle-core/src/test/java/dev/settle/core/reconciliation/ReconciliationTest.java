package dev.settle.core.reconciliation;

import static dev.settle.core.support.IncomingMessages.expiring;
import static dev.settle.core.support.IncomingMessages.instruction;
import static dev.settle.core.support.IncomingMessages.withMessageId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.faults.FaultPoints.Point;
import dev.settle.core.incoming.IncomingPayment;
import dev.settle.core.payments.OperatorAction.Justification;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentState;
import dev.settle.core.payments.RepairNotAllowedException;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.settlement.Settlement;
import dev.settle.core.settlement.SettlementCycle;
import dev.settle.core.settlement.SettlementCycles;
import dev.settle.core.support.Await;
import dev.settle.core.support.ClearedPayments;
import dev.settle.core.support.IncomingMessages;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.SimulatedCrashes;
import dev.settle.core.support.StubParticipant;
import dev.settle.messages.BankStatement;
import dev.settle.messages.TransactionStatus;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** The bank's statement is written by the test, so that it can differ from Settle's records in any way. */
@IntegrationTest
@Import({ClearedPayments.class, IncomingMessages.class})
class ReconciliationTest {

    static final Instant CUT_OFF = Instant.parse("2032-02-10T15:00:00Z");

    @LocalServerPort int port;
    @Autowired Reconciliation reconciliation;
    @Autowired Settlement settlement;
    @Autowired SettlementCycles cycles;
    @Autowired ClearedPayments payments;
    @Autowired IncomingMessages incoming;
    @Autowired LedgerFixtures fixtures;
    @Autowired ParticipantRegistry participants;
    @Autowired SimulatedCrashes crashes;
    @Autowired MutableClock clock;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;

    Currency currency;
    StubParticipant bank;
    /** What the bank has booked, in order. */
    List<BankStatement.Entry> books = new ArrayList<>();
    long entriesBefore;

    @BeforeEach
    void setUp() {
        currency = payments.unusedCurrency();
        bank = StubParticipant.start();
        participants.upsert(bank.code(), "Bank", bank.baseUrl());
        clock.setTo(CUT_OFF.minusSeconds(3600));
    }

    @AfterEach
    void tearDown() {
        crashes.disarm();
        clock.reset();
        bank.close();
    }

    @Test
    void aStatementThatAgreesMatchesEveryPaymentAndRaisesNothing() {
        Payment first = payments.cleared(currency, bank, 1_000);
        Payment second = payments.cleared(currency, bank, 1_000);
        book(first);
        book(second);
        long cycle = settle(first);

        assertThat(reconcile(cycle, books)).isTrue();

        assertThat(items(cycle)).containsExactlyInAnyOrder("MATCHED " + first.id(), "MATCHED " + second.id());
        assertThat(exceptions()).isEmpty();
        assertThat(reconciliation.statements(cycle)).singleElement().satisfies(statement -> {
            assertThat(statement.lines()).isEqualTo(2);
            assertThat(statement.totalMinorUnits()).isEqualTo(2_000);
            assertThat(statement.matched()).isEqualTo(2);
            assertThat(statement.exceptions()).isZero();
        });
        assertThat(bank.statementRequests()).singleElement().asString()
                .isEqualTo("currency=" + currency + "&from=" + CUT_OFF.minus(Duration.ofDays(1)) + "&to=" + CUT_OFF);
    }

    /** V3 with every kind of mismatch at once, and none of them touches the ledger or a payment. */
    @Test
    void everyMismatchIsRaisedWithItsReason() {
        Payment fine = payments.cleared(currency, bank, 100);
        Payment missing = payments.cleared(currency, bank, 200);
        Payment wrongAmount = payments.cleared(currency, bank, 300);
        Payment wrongAccount = payments.cleared(currency, bank, 400);
        Payment twice = payments.cleared(currency, bank, 500);
        Payment refunded = payments.routed(currency, bank, 600);
        payments.report(refunded, bank, TransactionStatus.RJCT);
        book(fine);
        books.add(entry(payments.messageId(wrongAmount), wrongAmount, "3.01", "B-1"));
        books.add(entry(payments.messageId(wrongAccount), wrongAccount, "4.00", "B-2"));
        book(twice);
        book(twice);
        book(refunded);
        books.add(new BankStatement.Entry("INVENTED", UUID.randomUUID().toString(), null, "9.99", "B-1", clock.instant()));
        long cycle = settle(fine);

        reconcile(cycle, books);

        assertThat(items(cycle)).containsExactlyInAnyOrder(
                "MATCHED " + fine.id(),
                "MISSING_FROM_STATEMENT " + missing.id(),
                "AMOUNT_MISMATCH " + wrongAmount.id(),
                "WRONG_ACCOUNT " + wrongAccount.id(),
                "MATCHED " + twice.id(),
                "DUPLICATE_LINE " + twice.id(),
                "REFUNDED_HERE " + refunded.id(),
                "UNKNOWN_PAYMENT null");
        assertThat(exceptions()).hasSize(6).allSatisfy(e -> assertThat(e.resolution()).isNull());
        assertThat(exceptions()).filteredOn(e -> e.kind().equals("AMOUNT_MISMATCH")).singleElement().satisfies(e -> {
            assertThat(e.reason()).isEqualTo("the bank booked 301 minor units, the payment is 300");
            assertThat(e.paymentMinorUnits()).isEqualTo(300);
            assertThat(e.bookedMinorUnits()).isEqualTo(301);
            assertThat(e.bankCode()).isEqualTo(bank.code());
        });
        assertThat(journalEntries()).as("reconciliation posts nothing").isEqualTo(entriesBefore);
        assertThat(payments.state(missing.id())).isEqualTo(PaymentState.SETTLED);
        assertThat(payments.state(refunded.id())).isEqualTo(PaymentState.REVERSED);
    }

    @Test
    void reconcilingAgainChangesNothing() {
        Payment payment = payments.cleared(currency, bank, 100);
        long cycle = settle(payment);
        reconcile(cycle, books);
        List<String> before = items(cycle);

        book(payment); // even if the bank would now say something else
        assertThat(reconcile(cycle, books)).isFalse();

        assertThat(items(cycle)).isEqualTo(before).containsExactly("MISSING_FROM_STATEMENT " + payment.id());
        assertThat(journalEntries()).isEqualTo(entriesBefore);
        assertThat(bank.statementRequests()).as("not even asked again").hasSize(1);
    }

    @Test
    void manyAtOnceStoreOneStatement() {
        Payment payment = payments.cleared(currency, bank, 100);
        book(payment);
        long cycle = settle(payment);
        String statement = json.writeValueAsString(statement(cycle, books));
        bank.answerStatements(() -> statement);

        var runs = java.util.stream.IntStream.range(0, 8).mapToObj(i -> CompletableFuture.supplyAsync(
                () -> reconciliation.reconcile(cycle, bank.code()), task -> Thread.ofVirtual().start(task))).toList();

        assertThat(runs.stream().map(CompletableFuture::join).filter(done -> done)).hasSize(1);
        assertThat(items(cycle)).containsExactly("MATCHED " + payment.id());
    }

    /** The bank paid before the cut-off. Its report was lost, and Settle learned of it in the next cycle. */
    @Test
    void aLineThatCameBeforeThePaymentClearedIsExplainedByTheNextCycle() {
        Payment inTime = payments.cleared(currency, bank, 100);
        Payment late = payments.routed(currency, bank, 200);
        book(inTime);
        book(late);
        long first = settle(inTime);
        reconcile(first, books);
        assertThat(exceptions()).singleElement().satisfies(e -> {
            assertThat(e.kind()).isEqualTo("NOT_CLEARED_HERE");
            assertThat(e.reason()).contains("still ROUTED");
        });

        payments.report(late, bank, TransactionStatus.ACSC);
        long second = payments.cycleOf(late);
        clock.setTo(CUT_OFF.plus(Duration.ofDays(1)));
        settlement.settle(second);
        reconcile(second, List.of());

        assertThat(second).isNotEqualTo(first);
        assertThat(items(second)).containsExactly("MATCHED " + late.id());
        assertThat(exceptions()).isEmpty();
        assertThat(reconciliation.exceptions(false, 100)).filteredOn(e -> late.id().equals(e.paymentId()))
                .singleElement().satisfies(e -> {
                    assertThat(e.resolution().operator()).isNull();
                    assertThat(e.resolution().reason()).startsWith("matched later");
                });
    }

    /** The bank already knows the payment has cleared here, although this cycle does not contain it. */
    @Test
    void aLineForAPaymentThatClearedJustAfterTheCutOffMatchesAtOnce() {
        Payment inTime = payments.cleared(currency, bank, 100);
        Payment late = payments.routed(currency, bank, 200);
        book(inTime);
        book(late);
        clock.setTo(CUT_OFF);
        payments.report(late, bank, TransactionStatus.ACSC);
        long first = payments.cycleOf(inTime);
        settlement.settle(first);

        reconcile(first, books);
        assertThat(items(first)).containsExactlyInAnyOrder("MATCHED " + inTime.id(), "MATCHED " + late.id());

        clock.setTo(CUT_OFF.plus(Duration.ofDays(1)));
        long second = payments.cycleOf(late);
        settlement.settle(second);
        reconcile(second, List.of());
        assertThat(items(second)).as("accounted for already").isEmpty();
        assertThat(exceptions()).isEmpty();
    }

    /** The bank's clock runs ahead, so its line is on the statement after the one Settle expects. */
    @Test
    void aMissingLineThatTurnsUpOnTheNextStatementClosesItsException() {
        Payment payment = payments.cleared(currency, bank, 100);
        long first = settle(payment);
        reconcile(first, List.of());
        assertThat(exceptions()).extracting(ReconciliationException::kind).containsExactly("MISSING_FROM_STATEMENT");

        book(payment);
        long second = payments.cycleOf(payments.cleared(currency, bank, 5));
        clock.setTo(CUT_OFF.plus(Duration.ofDays(1)));
        settlement.settle(second);
        reconcile(second, books);

        assertThat(items(second)).contains("MATCHED " + payment.id());
        assertThat(exceptions()).noneMatch(e -> payment.id().equals(e.paymentId()));
    }

    @Test
    void aStatementThatIsUnreadableOrNotWhatWasAskedForIsRefused() {
        Payment payment = payments.cleared(currency, bank, 100);
        book(payment);
        long cycle = settle(payment);
        BankStatement good = statement(cycle, books);
        List<UnaryOperator<BankStatement>> faults = List.of(
                s -> new BankStatement("X", null, "OTHER", s.currency(), s.fromDateTime(), s.toDateTime(), 1, "1.00", s.entries()),
                s -> new BankStatement("X", null, s.servicer(), "ZZZ", s.fromDateTime(), s.toDateTime(), 1, "1.00", s.entries()),
                s -> new BankStatement("X", null, s.servicer(), s.currency(), s.fromDateTime(), s.toDateTime().plusSeconds(1), 1, "1.00", s.entries()),
                s -> new BankStatement("X", null, s.servicer(), s.currency(), s.fromDateTime(), s.toDateTime(), 2, "1.00", s.entries()),
                s -> new BankStatement("X", null, s.servicer(), s.currency(), s.fromDateTime(), s.toDateTime(), 1, "2.00", s.entries()),
                s -> new BankStatement("X", null, s.servicer(), s.currency(), s.fromDateTime(), s.toDateTime(), 1, "1.001", s.entries()),
                s -> withEntry(s, "-1.00", CUT_OFF.minusSeconds(1)),
                s -> withEntry(s, "1.00", CUT_OFF));
        for (int i = 0; i < faults.size(); i++) {
            String body = json.writeValueAsString(faults.get(i).apply(good));
            bank.answerStatements(() -> body);
            assertThat(reconciliation.reconcile(cycle, bank.code())).as("fault %d", i).isFalse();
        }
        for (String body : List.of("", "not json", "{}", "{\"entries\":null}")) {
            bank.answerStatements(() -> body);
            assertThat(reconciliation.reconcile(cycle, bank.code())).as(body).isFalse();
        }
        bank.answerStatements(() -> null);
        assertThat(reconciliation.reconcile(cycle, bank.code())).as("HTTP 503").isFalse();
        assertThat(reconciliation.statements(cycle)).isEmpty();
        assertThat(items(cycle)).isEmpty();

        assertThat(reconcile(cycle, books)).as("the right statement still works").isTrue();
        assertThat(items(cycle)).containsExactly("MATCHED " + payment.id());
    }

    @Test
    void aCrashStoresNothingAndTheNextRunStartsOver() {
        Payment payment = payments.cleared(currency, bank, 100);
        long cycle = settle(payment);
        crashes.crashAt(Point.BEFORE_RECONCILIATION_COMMIT);

        assertThatThrownBy(() -> reconcile(cycle, books)).isInstanceOf(SimulatedCrashes.Crash.class);
        assertThat(reconciliation.statements(cycle)).isEmpty();
        assertThat(exceptions()).isEmpty();

        assertThat(reconcile(cycle, books)).isTrue();
        assertThat(exceptions()).hasSize(1);
    }

    @Test
    void theBackgroundRunAsksForTheOldestStatementFirst() {
        Payment first = payments.cleared(currency, bank, 100);
        long firstCycle = settle(first);
        long secondCycle = payments.cycleOf(payments.cleared(currency, bank, 200));
        clock.setTo(CUT_OFF.plus(Duration.ofDays(1)));
        settlement.settle(secondCycle);
        bank.answerStatements(() -> null);

        reconciliation.poll();

        assertThat(requests()).singleElement().asString().endsWith("&to=" + CUT_OFF);
        assertThat(reconciliation.statements(firstCycle)).isEmpty();
        reconcile(firstCycle, List.of());
        reconciliation.poll();
        assertThat(requests()).last().asString().endsWith("&to=" + CUT_OFF.plus(Duration.ofDays(1)));
    }

    @Test
    void anExceptionIsResolvedOnceByAPersonWithAReason() {
        Payment payment = payments.cleared(currency, bank, 100);
        reconcile(settle(payment), books);
        long id = exceptions().getFirst().id();

        var resolved = reconciliation.resolve(id, new Justification(" Dineo ", "bank confirmed by phone")).orElseThrow();

        assertThat(resolved.resolution().operator()).isEqualTo("Dineo");
        assertThat(exceptions()).isEmpty();
        assertThatThrownBy(() -> reconciliation.resolve(id, new Justification("Dineo", "again")))
                .isInstanceOf(RepairNotAllowedException.class).hasMessageContaining("already resolved");
        assertThat(reconciliation.resolve(-1, new Justification("Dineo", "none"))).isEmpty();
        assertThat(journalEntries()).as("it moves no money").isEqualTo(entriesBefore);
        assertThat(payments.state(payment.id())).isEqualTo(PaymentState.SETTLED);
    }

    /** V3 for the payments the bank sent. Its statement has them as debits of its own customers. */
    @Test
    void paymentsFromTheBankAreReconciledToo() {
        String customer = fixtures.customer(currency, 0).code();
        IncomingPayment fine = incoming.receive(instruction(bank.code(), customer, "1.00", currency));
        IncomingPayment missing = incoming.receive(instruction(bank.code(), customer, "2.00", currency));
        IncomingPayment wrongAmount = incoming.receive(instruction(bank.code(), customer, "3.00", currency));
        IncomingPayment wrongAccount = incoming.receive(instruction(bank.code(), customer, "4.00", currency));
        IncomingPayment twice = incoming.receive(instruction(bank.code(), customer, "5.00", currency));
        IncomingPayment rejected = incoming.receive(instruction(bank.code(), "CUST-NOBODY", "6.00", currency));
        Payment sent = payments.cleared(currency, bank, 700);
        book(sent);
        books.add(debit(fine, "1.00", customer));
        books.add(debit(wrongAmount, "3.01", customer));
        books.add(debit(wrongAccount, "4.00", "CUST-OTHER"));
        books.add(debit(twice, "5.00", customer));
        books.add(debit(twice, "5.00", customer));
        books.add(debit(rejected, "6.00", "CUST-NOBODY"));
        books.add(new BankStatement.Entry("LOST", "MSG-LOST", "E2E-LOST", "9.00", customer, clock.instant(), BankStatement.Entry.DEBIT));
        long cycle = settle(sent);
        assertThat(fine.settlementCycleId()).isEqualTo(cycle);

        reconcile(cycle, books);

        assertThat(items(cycle)).containsExactlyInAnyOrder("MATCHED " + sent.id(), "MATCHED " + fine.id(),
                "MISSING_FROM_STATEMENT " + missing.id(), "AMOUNT_MISMATCH " + wrongAmount.id(), "WRONG_ACCOUNT " + wrongAccount.id(),
                "MATCHED " + twice.id(), "DUPLICATE_LINE " + twice.id(), "REJECTED_HERE " + rejected.id(), "UNKNOWN_PAYMENT null");
        assertThat(exceptions()).filteredOn(e -> e.kind().equals("REJECTED_HERE")).singleElement().satisfies(e -> {
            assertThat(e.incomingPaymentId()).isEqualTo(rejected.id());
            assertThat(e.paymentId()).isNull();
            assertThat(e.reason()).isEqualTo("the bank debited its customer, but Settle rejected the payment");
        });
        assertThat(exceptions()).filteredOn(e -> e.kind().equals("UNKNOWN_PAYMENT")).singleElement().satisfies(e ->
                assertThat(e.reason()).startsWith("no payment from this bank"));
    }

    /** The two directions have separate ids: a credit with the id of an incoming payment does not explain it. */
    @Test
    void aLineOfOneDirectionNeverMatchesAPaymentOfTheOther() {
        String customer = fixtures.customer(currency, 0).code();
        IncomingPayment received = incoming.receive(instruction(bank.code(), customer, "1.00", currency));
        Payment sent = payments.cleared(currency, bank, 200);
        books.add(new BankStatement.Entry("A", received.messageId(), received.endToEndId(), "1.00", customer, clock.instant()));
        books.add(new BankStatement.Entry("B", payments.messageId(sent), sent.id().toString(), "2.00", "B-1", clock.instant(),
                BankStatement.Entry.DEBIT));
        long cycle = settle(sent);

        reconcile(cycle, books);

        assertThat(items(cycle)).containsExactlyInAnyOrder("UNKNOWN_PAYMENT null", "UNKNOWN_PAYMENT null",
                "MISSING_FROM_STATEMENT " + received.id(), "MISSING_FROM_STATEMENT " + sent.id());
    }

    /** The bank rejected its first message's answer and sent the reference again: the credited one is matched. */
    @Test
    void aReferenceThatWasRejectedOnceMatchesTheCredit() {
        String customer = fixtures.customer(currency, 0).code();
        var message = expiring(instruction(bank.code(), customer, "1.00", currency), clock.instant().minusSeconds(1));
        incoming.receive(message);
        IncomingPayment credited = incoming.receive(expiring(withMessageId(message, message.messageId() + "-2"), null));
        books.add(new BankStatement.Entry("A", "unreadable", message.endToEndId(), "1.00", customer, clock.instant(), BankStatement.Entry.DEBIT));
        clock.setTo(CUT_OFF);
        settlement.settle(credited.settlementCycleId());

        reconcile(credited.settlementCycleId(), books);

        assertThat(items(credited.settlementCycleId())).containsExactly("MATCHED " + credited.id());
    }

    /** A line that comes a cycle later explains an incoming payment that was missing, as it does for one Settle sent. */
    @Test
    void aLaterDebitClosesTheException() {
        String customer = fixtures.customer(currency, 0).code();
        IncomingPayment payment = incoming.receive(instruction(bank.code(), customer, "1.00", currency));
        clock.setTo(CUT_OFF);
        settlement.settle(payment.settlementCycleId());
        reconcile(payment.settlementCycleId(), List.of());
        assertThat(exceptions()).singleElement().satisfies(e -> assertThat(e.incomingPaymentId()).isEqualTo(payment.id()));
        long next = settleWithoutPayments();

        reconcile(next, List.of(debit(payment, "1.00", customer)));

        assertThat(items(next)).containsExactly("MATCHED " + payment.id());
        assertThat(exceptions()).isEmpty();
    }

    /** What the settlement page needs: a cycle, its differences, the entry that paid the bank, and the way back. */
    @Test
    void anOperatorCanFollowACycleToItsDifferencesItsEntryAndItsPayments() {
        Payment payment = payments.cleared(currency, bank, 300);
        long cycle = payments.cycleOf(payment);
        assertThat(object("/ops/settlement-cycles/" + cycle)).containsEntry("status", "OPEN")
                .containsEntry("positions", List.of(Map.of("bankCode", bank.code(), "own", false, "payments", 1, "outgoing", "3.00",
                        "incomingPayments", 0, "incoming", "0.00", "net", "3.00")));

        books.add(entry(payments.messageId(payment), payment, "3.01", "B-1"));
        settle(payment);
        reconcile(cycle, books);

        Map<String, Object> settled = object("/ops/settlement-cycles/" + cycle);
        assertThat(settled).containsEntry("status", "SETTLED");
        assertThat(list("/ops/reconciliation-exceptions?cycleId=" + cycle)).singleElement().satisfies(e ->
                assertThat(e).containsEntry("kind", "AMOUNT_MISMATCH").containsEntry("paymentId", payment.id().toString()));
        assertThat(list("/ops/reconciliation-exceptions?cycleId=0&includeResolved=true")).isEmpty();
        assertThat(object("/ops/ledger-entries/" + settled.get("journalEntryId"))).containsEntry("type", "SETTLEMENT")
                .extractingByKey("lines").asString()
                .contains("Due to " + bank.code() + " " + currency, "debit=3.00", "Settlement account at the central bank", "credit=3.00");
        assertThat(object("/ops/payments/" + payment.id() + "/history")).containsEntry("settlementCycleId", (int) cycle);
    }

    @Test
    void anOpenCycleCannotBeReconciled() {
        long cycle = payments.cycleOf(payments.cleared(currency, bank, 100));
        assertThatThrownBy(() -> reconciliation.reconcile(cycle, bank.code())).isInstanceOf(IllegalArgumentException.class);
    }

    /** PostgreSQL cannot store NUL: such a statement is unusable, like one that does not add up. */
    @Test
    void aStatementWithNulInItsTextIsRefused() {
        Payment payment = payments.cleared(currency, bank, 100);
        books.add(entry(payments.messageId(payment), payment, "1.00", "B-1\0"));
        long cycle = settle(payment);

        assertThat(reconcile(cycle, books)).isFalse();

        assertThat(reconciliation.statements(cycle)).isEmpty();
    }

    private long settle(Payment anyInTheCycle) {
        clock.setTo(CUT_OFF);
        long cycle = payments.cycleOf(anyInTheCycle);
        settlement.settle(cycle);
        entriesBefore = journalEntries();
        return cycle;
    }

    /** Valid JSON that says nothing. It was taken for a statement once, and then nothing was compared. */
    @Test
    void theStatementNullIsRefused() {
        long cycle = settleWithoutPayments();
        answer(cycle, "null");
        assertThat(refused(true)).singleElement().satisfies(refused -> assertThat(refused.kind()).isEqualTo(RefusedStatement.Kind.UNREADABLE));
    }

    /** R-15. A refusal is not only a line in the log. */
    @Test
    void anOperatorSeesWhichStatementIsRefusedWhyAndWhatWaitsForIt() {
        long first = settleWithoutPayments();
        long second = settleWithoutPayments();
        BankStatement good = statement(first, List.of());

        answer(first, "{\"nonsense\":true}");
        assertThat(refused(true)).singleElement().satisfies(refused -> {
            assertThat(refused.kind()).isEqualTo(RefusedStatement.Kind.UNREADABLE);
            assertThat(refused.cycleId()).isEqualTo(first);
            assertThat(refused.currency()).isEqualTo(currency.getCurrencyCode());
            assertThat(refused.reason()).startsWith("unreadable: ");
            assertThat(refused.answerStart()).isEqualTo("{\"nonsense\":true}");
            assertThat(refused.answerLength()).isEqualTo(17);
            assertThat(refused.times()).isEqualTo(1);
            assertThat(refused.laterWaiting()).isEqualTo(1);
            assertThat(refused.firstRefusedAt()).isEqualTo(refused.lastRefusedAt());
            assertThat(refused.resolvedAt()).isNull();
        });

        answer(first, json.writeValueAsString(new BankStatement("X", null, good.servicer(), good.currency(),
                good.fromDateTime(), good.toDateTime(), 2, "0.00", List.of())));
        assertThat(refused(true)).as("one line for a statement, with the latest reason").singleElement().satisfies(refused -> {
            assertThat(refused.kind()).isEqualTo(RefusedStatement.Kind.INVALID);
            assertThat(refused.reason()).isEqualTo("it announces 2 entries and has 0");
            assertThat(refused.times()).isEqualTo(2);
            assertThat(refused.lastRefusedAt()).isAfter(refused.firstRefusedAt());
        });

        RestClient http = RestClient.create("http://localhost:" + port);
        assertThat(http.get().uri("/ops/refused-statements").retrieve().body(String.class))
                .contains("\"bankCode\":\"" + bank.code() + "\"", "\"reason\":\"it announces 2 entries and has 0\"", "\"laterWaiting\":1");
        assertThat(http.get().uri("/ops/desk").retrieve().body(String.class)).contains("\"bankCode\":\"" + bank.code() + "\"");

        bank.answerStatements(() -> null); // the bank is away: nothing new is refused, and nothing is solved
        reconciliation.reconcile(first, bank.code());
        assertThat(refused(true)).singleElement().satisfies(refused -> assertThat(refused.times()).isEqualTo(2));

        assertThat(reconcile(first, List.of())).isTrue();
        assertThat(refused(true)).isEmpty();
        assertThat(refused(false)).singleElement().satisfies(refused -> {
            assertThat(refused.resolvedAt()).isNotNull();
            assertThat(refused.laterWaiting()).isZero();
            assertThat(refused.times()).isEqualTo(2);
        });
        assertThat(reconcile(second, List.of())).as("the later one is no longer held up").isTrue();
    }

    /** R-15. One bad statement used to keep every later one of that bank and currency from being asked for. */
    @Test
    void aRefusedStatementDoesNotHoldUpLaterOnes() {
        long first = settleWithoutPayments();
        long second = settleWithoutPayments();
        answer(first, "not json");
        String next = json.writeValueAsString(statement(second, List.of()));
        bank.answerStatements(() -> next);

        assertThat(reconciliation.poll()).isPositive();

        assertThat(reconciliation.statements(second)).hasSize(1);
        assertThat(reconciliation.statements(first)).isEmpty();
        assertThat(refusedHere()).singleElement().satisfies(refused -> assertThat(refused.laterWaiting()).isZero());
    }

    /** Often enough that a corrected statement is soon taken, and not every ten seconds for ever. */
    @Test
    void aRefusedStatementIsAskedForAgainLessAndLessOften() {
        long cycle = settleWithoutPayments();
        answer(cycle, "not json");
        int asked = requests().size();

        reconciliation.poll();
        assertThat(requests()).as("refused a moment ago").hasSize(asked);

        refusedAgo(cycle, 11, 1);
        reconciliation.poll();
        assertThat(requests()).as("10 seconds after the first refusal").hasSize(asked + 1);

        refusedAgo(cycle, 11, 2);
        reconciliation.poll();
        assertThat(requests()).as("the second pause is longer").hasSize(asked + 1);

        refusedAgo(cycle, 601, 1_000);
        String good = json.writeValueAsString(statement(cycle, List.of()));
        bank.answerStatements(() -> good);
        reconciliation.poll();
        assertThat(reconciliation.statements(cycle)).as("never longer than ten minutes").hasSize(1);
        assertThat(refusedHere()).isEmpty();
    }

    /**
     * Statements that arrive out of order lead to the same end as in order. The bank paid both late payments
     * on the first day, and Settle learned of one of them on the second.
     */
    @Test
    void aStatementThatIsCorrectedLateExplainsWhatTheLaterOneCouldNot() {
        Payment inTime = payments.cleared(currency, bank, 100);
        Payment late = payments.routed(currency, bank, 200);
        book(inTime);
        book(late);
        long first = settle(inTime);
        payments.report(late, bank, TransactionStatus.ACSC);
        long second = payments.cycleOf(late);
        clock.setTo(CUT_OFF.plus(Duration.ofDays(1)));
        settlement.settle(second);
        answer(first, "not json");

        assertThat(reconcile(second, List.of())).isTrue();
        assertThat(exceptions()).singleElement().satisfies(e -> {
            assertThat(e.kind()).isEqualTo("MISSING_FROM_STATEMENT");
            assertThat(e.reason()).contains("settlement cycle " + first).contains("not usable yet");
        });

        assertThat(reconcile(first, books)).isTrue();
        assertThat(items(first)).containsExactlyInAnyOrder("MATCHED " + inTime.id(), "MATCHED " + late.id());
        assertThat(exceptions()).as("explained by the first statement").isEmpty();
    }

    /** A payment that both statements list is a duplicate, whichever of them comes first. */
    @Test
    void aPaymentOnTwoStatementsIsADuplicateInEitherOrder() {
        Payment payment = payments.cleared(currency, bank, 100);
        book(payment);
        long first = settle(payment);
        long second = settleWithoutPayments();
        answer(first, "not json");

        reconcile(second, books);
        reconcile(first, books);

        assertThat(items(second)).containsExactly("MATCHED " + payment.id());
        assertThat(items(first)).containsExactly("DUPLICATE_LINE " + payment.id());
    }

    /** Each bank is caught up with by itself, so one that does not answer costs the others nothing. */
    @Test
    void aBankThatHangsDoesNotHoldUpTheStatementsOfAnother() {
        Payment payment = payments.cleared(currency, bank, 100);
        book(payment);
        try (StubParticipant hanging = StubParticipant.start()) {
            participants.upsert(hanging.code(), "Hanging", hanging.baseUrl());
            hanging.stall(StubParticipant.Stall.SILENT);
            long first = settle(payment);
            long second = settleWithoutPayments();
            long third = settleWithoutPayments();
            Map<Instant, String> statements = Map.of(
                    cycles.find(first).orElseThrow().closesAt(), json.writeValueAsString(statement(first, books)),
                    cycles.find(second).orElseThrow().closesAt(), json.writeValueAsString(statement(second, List.of())),
                    cycles.find(third).orElseThrow().closesAt(), json.writeValueAsString(statement(third, List.of())));
            bank.answerStatements(() -> statements.get(Instant.parse(bank.statementRequests().getLast().replaceAll(".*&to=", ""))));

            CompletableFuture<Integer> run = CompletableFuture.supplyAsync(() -> reconciliation.catchUp(),
                    task -> Thread.ofVirtual().start(task));
            Await.until(() -> Stream.of(first, second, third).allMatch(cycle -> !reconciliation.statements(cycle).isEmpty()));

            assertThat(run).as("the other bank is still being waited for").isNotDone();
            run.join();
            assertThat(hanging.statementRequests()).filteredOn(request -> request.startsWith("currency=" + currency)).hasSize(1);
        }
        assertThat(exceptions()).isEmpty();
    }

    /** The background run also asks for the cycles of other tests, whose currencies differ. */
    private List<RefusedStatement> refusedHere() {
        return refused(true).stream().filter(r -> r.currency().equals(currency.getCurrencyCode())).toList();
    }

    private void refusedAgo(long cycle, int seconds, int times) {
        jdbc.sql("UPDATE refused_statement SET last_refused_at = now() - ? * interval '1 second', times = ? WHERE cycle_id = ?")
                .params(seconds, times, cycle).update();
    }

    @Test
    void aStatementOverTheSizeLimitIsRefusedWholeAndShown() {
        long cycle = settleWithoutPayments();
        String body = json.writeValueAsString(statement(cycle, List.of()));

        answer(cycle, body + " ".repeat(10 * 1024 * 1024 + 1 - body.length()));

        assertThat(reconciliation.statements(cycle)).isEmpty();
        assertThat(refused(true)).singleElement().satisfies(refused -> {
            assertThat(refused.kind()).isEqualTo(RefusedStatement.Kind.TOO_LARGE);
            assertThat(refused.reason()).contains("more than 10485760 bytes");
            assertThat(refused.answerStart()).isNull();
        });
        assertThat(reconcile(cycle, List.of())).isTrue();
    }

    /** The bank gives an old id again. That failed in the database at every attempt and showed only as an error in the log. */
    @Test
    void aStatementWithTheIdOfAnEarlierOneIsRefusedAndShown() {
        long first = settleWithoutPayments();
        long second = settleWithoutPayments();
        assertThat(reconcile(first, List.of())).isTrue();
        BankStatement next = statement(second, List.of());

        answer(second, json.writeValueAsString(new BankStatement("STM-" + first, null, next.servicer(), next.currency(),
                next.fromDateTime(), next.toDateTime(), 0, "0.00", List.of())));

        assertThat(refused(true)).singleElement().satisfies(refused ->
                assertThat(refused.reason()).isEqualTo("its id STM-" + first + " belongs to an earlier statement"));
        assertThat(reconcile(second, List.of())).isTrue();
    }

    @Test
    void amountsThatAddUpToMoreThanSettleCanCountAreRefusedAndShown() {
        long cycle = settleWithoutPayments();
        BankStatement good = statement(cycle, List.of());
        String most = "92233720368547758.07";
        var entry = new BankStatement.Entry("E", null, null, most, "B-1", good.toDateTime().minusSeconds(1));

        answer(cycle, json.writeValueAsString(new BankStatement("X", null, good.servicer(), good.currency(),
                good.fromDateTime(), good.toDateTime(), 2, most, List.of(entry, entry))));

        assertThat(refused(true)).singleElement().satisfies(refused ->
                assertThat(refused.reason()).isEqualTo("its entries add up to more than an amount can be"));
        assertThat(reconcile(cycle, List.of())).isTrue();
    }

    /** A settled cycle of this test's currency that nothing cleared in: the first ends at the cut-off, each next one a day later. */
    private long settleWithoutPayments() {
        long cycle = jdbc.sql("""
                        INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at)
                        SELECT :currency, coalesce(max(business_date) + 1, CAST(:day AS date)),
                               coalesce(max(closes_at), CAST(:cutOff AS timestamptz) - interval '1 day'),
                               coalesce(max(closes_at) + interval '1 day', CAST(:cutOff AS timestamptz))
                          FROM settlement_cycle WHERE currency = :currency
                        RETURNING id
                        """)
                .param("currency", currency.getCurrencyCode()).param("day", LocalDate.of(2032, 2, 10))
                .param("cutOff", Timestamp.from(CUT_OFF)).query(Long.class).single();
        clock.setTo(cycles.find(cycle).orElseThrow().closesAt());
        settlement.settle(cycle);
        return cycle;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> object(String uri) {
        return RestClient.create("http://localhost:" + port).get().uri(uri).retrieve().body(Map.class);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> list(String uri) {
        return RestClient.create("http://localhost:" + port).get().uri(uri).retrieve().body(List.class);
    }

    private void answer(long cycle, String body) {
        bank.answerStatements(() -> body);
        assertThat(reconciliation.reconcile(cycle, bank.code())).isFalse();
    }

    private List<RefusedStatement> refused(boolean openOnly) {
        return reconciliation.refused(openOnly, 1_000).stream().filter(r -> r.bankCode().equals(bank.code())).toList();
    }

    private boolean reconcile(long cycle, List<BankStatement.Entry> entries) {
        // Entries keep the period they are asked for, whatever the clock said when they were booked.
        SettlementCycle period = cycles.find(cycle).orElseThrow();
        String body = json.writeValueAsString(statement(cycle, entries.stream()
                .map(e -> new BankStatement.Entry(e.entryReference(), e.originalMessageId(), e.originalEndToEndId(), e.amount(),
                        e.creditorAccount(), period.closesAt().minusSeconds(1), e.creditDebitIndicator())).toList()));
        bank.answerStatements(() -> body);
        return reconciliation.reconcile(cycle, bank.code());
    }

    private BankStatement statement(long cycle, List<BankStatement.Entry> entries) {
        SettlementCycle period = cycles.find(cycle).orElseThrow();
        String sum = entries.stream().map(e -> new BigDecimal(e.amount())).reduce(BigDecimal.ZERO, BigDecimal::add).toPlainString();
        return new BankStatement("STM-" + cycle, Instant.now(), bank.code(), currency.getCurrencyCode(), period.opensAt(),
                period.closesAt(), entries.size(), sum, entries);
    }

    private static BankStatement withEntry(BankStatement s, String amount, Instant bookedAt) {
        return new BankStatement("X", null, s.servicer(), s.currency(), s.fromDateTime(), s.toDateTime(), 1, amount,
                List.of(new BankStatement.Entry("E", null, null, amount, "B-1", bookedAt)));
    }

    private void book(Payment payment) {
        books.add(entry(payments.messageId(payment), payment, payment.amount().toMajorUnits().toPlainString(), "B-1"));
    }

    private BankStatement.Entry entry(String messageId, Payment payment, String amount, String account) {
        return new BankStatement.Entry("E-" + (books.size() + 1), messageId, payment.id().toString(), amount, account, clock.instant());
    }

    private BankStatement.Entry debit(IncomingPayment payment, String amount, String account) {
        return new BankStatement.Entry("E-" + (books.size() + 1), payment.messageId(), payment.endToEndId(), amount, account,
                clock.instant(), BankStatement.Entry.DEBIT);
    }

    /** Only this test's currency: other tests leave settled cycles that every bank is asked about. */
    private List<String> requests() {
        return bank.statementRequests().stream().filter(query -> query.contains("currency=" + currency)).toList();
    }

    private List<String> items(long cycle) {
        return jdbc.sql("""
                        SELECT i.result || ' ' || coalesce(coalesce(i.payment_id, i.incoming_payment_id)::text, 'null') FROM reconciliation_item i
                          JOIN participant_statement s ON s.id = i.statement_id
                         WHERE s.cycle_id = ? AND s.participant_code = ? ORDER BY i.id
                        """).params(cycle, bank.code()).query(String.class).list();
    }

    /** This bank's open exceptions. */
    private List<ReconciliationException> exceptions() {
        return reconciliation.exceptions(true, 1_000).stream().filter(e -> e.bankCode().equals(bank.code())).toList();
    }

    private long journalEntries() {
        return jdbc.sql("SELECT count(*) FROM journal_entry WHERE currency = ?").param(currency.getCurrencyCode())
                .query(Long.class).single();
    }
}
