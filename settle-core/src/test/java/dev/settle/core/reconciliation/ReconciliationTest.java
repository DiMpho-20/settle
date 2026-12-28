package dev.settle.core.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.faults.FaultPoints.Point;
import dev.settle.core.payments.OperatorAction.Justification;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentState;
import dev.settle.core.payments.RepairNotAllowedException;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.settlement.Settlement;
import dev.settle.core.settlement.SettlementCycle;
import dev.settle.core.settlement.SettlementCycles;
import dev.settle.core.support.ClearedPayments;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.SimulatedCrashes;
import dev.settle.core.support.StubParticipant;
import dev.settle.messages.BankStatement;
import dev.settle.messages.TransactionStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** The bank's statement is written by the test, so that it can differ from Settle's records in any way. */
@IntegrationTest
@Import(ClearedPayments.class)
class ReconciliationTest {

    static final Instant CUT_OFF = Instant.parse("2032-02-10T15:00:00Z");

    @Autowired Reconciliation reconciliation;
    @Autowired Settlement settlement;
    @Autowired SettlementCycles cycles;
    @Autowired ClearedPayments payments;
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

    @Test
    void anOpenCycleCannotBeReconciled() {
        long cycle = payments.cycleOf(payments.cleared(currency, bank, 100));
        assertThatThrownBy(() -> reconciliation.reconcile(cycle, bank.code())).isInstanceOf(IllegalArgumentException.class);
    }

    /** PostgreSQL cannot store NUL: such a statement is unusable, like one that does not add up. */
    @Test
    @Tag("known-gap")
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

    private boolean reconcile(long cycle, List<BankStatement.Entry> entries) {
        // Entries keep the period they are asked for, whatever the clock said when they were booked.
        SettlementCycle period = cycles.find(cycle).orElseThrow();
        String body = json.writeValueAsString(statement(cycle, entries.stream()
                .map(e -> new BankStatement.Entry(e.entryReference(), e.originalMessageId(), e.originalEndToEndId(), e.amount(),
                        e.creditorAccount(), period.closesAt().minusSeconds(1))).toList()));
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

    /** Only this test's currency: other tests leave settled cycles that every bank is asked about. */
    private List<String> requests() {
        return bank.statementRequests().stream().filter(query -> query.contains("currency=" + currency)).toList();
    }

    private List<String> items(long cycle) {
        return jdbc.sql("""
                        SELECT i.result || ' ' || coalesce(i.payment_id::text, 'null') FROM reconciliation_item i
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
