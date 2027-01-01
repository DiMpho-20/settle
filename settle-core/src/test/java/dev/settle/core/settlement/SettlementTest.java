package dev.settle.core.settlement;

import static dev.settle.core.support.IncomingMessages.instruction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.faults.FaultPoints.Point;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.payments.InternalAccounts;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentState;
import dev.settle.core.payments.StatusReportHandler;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.ClearedPayments;
import dev.settle.core.support.IncomingMessages;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.incoming.IncomingPayment;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedCrashes;
import dev.settle.core.support.StubParticipant;
import dev.settle.messages.TransactionStatus;
import java.time.Duration;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/**
 * Never calls {@code settleDue()}: with the clock in the future it would also settle the cycle that
 * the other tests sharing this database clear into. {@code SettlementEndToEndTest} covers it.
 */
@IntegrationTest
@Import({ClearedPayments.class, IncomingMessages.class})
class SettlementTest {

    /** 17:00 in Johannesburg on a day far from any other test's. */
    static final Instant CUT_OFF = Instant.parse("2031-05-14T15:00:00Z");

    @LocalServerPort int port;
    @Autowired MeterRegistry meters;
    @Autowired Settlement settlement;
    @Autowired SettlementCycles cycles;
    @Autowired ClearedPayments payments;
    @Autowired IncomingMessages incoming;
    @Autowired LedgerFixtures fixtures;
    @Autowired ParticipantRegistry participants;
    @Autowired InternalAccounts accounts;
    @Autowired Ledger ledger;
    @Autowired TransactionRunner tx;
    @Autowired SimulatedCrashes crashes;
    @Autowired MutableClock clock;
    @Autowired JdbcClient jdbc;

    Currency currency;
    StubParticipant bank;
    StubParticipant otherBank;

    @BeforeEach
    void setUp() {
        currency = payments.unusedCurrency();
        bank = StubParticipant.start();
        otherBank = StubParticipant.start();
        participants.upsert(bank.code(), "Bank", bank.baseUrl());
        participants.upsert(otherBank.code(), "Other bank", otherBank.baseUrl());
        clock.setTo(CUT_OFF.minusSeconds(3600));
    }

    @AfterEach
    void tearDown() {
        crashes.disarm();
        clock.reset();
        bank.close();
        otherBank.close();
    }

    @Test
    void oneEntryPaysEveryBankItsNetPosition() {
        Payment first = payments.cleared(currency, bank, 1_000);
        Payment second = payments.cleared(currency, bank, 250);
        Payment third = payments.cleared(currency, otherBank, 40);
        Payment open = payments.routed(currency, bank, 7);
        long cycle = payments.cycleOf(first);
        assertThat(owed(bank)).isEqualTo(1_250);

        clock.setTo(CUT_OFF);
        SettlementCycle settled = settlement.settle(cycle).orElseThrow();

        assertThat(settled.settled()).isTrue();
        assertThat(settled.businessDate()).hasToString("2031-05-14");
        assertThat(cycles.positions(cycle)).containsExactlyInAnyOrder(
                new SettlementPosition(bank.code(), 2, 0, 0, 1_250),
                new SettlementPosition(otherBank.code(), 1, 0, 0, 40),
                new SettlementPosition("SETTLE", 3, 0, 0, -1_290));
        assertThat(postings(settled.journalEntryId())).containsExactlyInAnyOrder(
                "DUE-TO-" + bank.code() + "-" + currency + " 1250",
                "DUE-TO-" + otherBank.code() + "-" + currency + " 40",
                "SETTLEMENT-" + currency + " -1290");
        assertThat(owed(bank)).isZero();
        assertThat(owed(otherBank)).isZero();
        assertThat(balance(accounts.settlement(currency))).isEqualTo(-1_290);
        for (Payment payment : List.of(first, second, third)) {
            assertThat(payments.state(payment.id())).isEqualTo(PaymentState.SETTLED);
            assertThat(lastTransition(payment)).isEqualTo("CLEARED>SETTLED settlement cycle " + cycle);
        }
        assertThat(payments.state(open.id())).as("not cleared, so not settled").isEqualTo(PaymentState.ROUTED);
        payments.report(open, bank, TransactionStatus.RJCT);
    }

    /** S1 with money going both ways: the entry moves the difference, and both debts are gone. */
    @Test
    void bothDirectionsAreNettedPerBank() {
        String customer = fixtures.customer(currency, 0).code();
        long cycle = payments.cycleOf(payments.cleared(currency, bank, 1_000));
        incoming.receive(instruction(bank.code(), customer, "3.00", currency));
        IncomingPayment evenOut = incoming.receive(instruction(otherBank.code(), customer, "0.40", currency));
        payments.cleared(currency, otherBank, 40);
        assertThat(owedBy(bank)).isEqualTo(300);

        clock.setTo(CUT_OFF);
        SettlementCycle settled = settlement.settle(cycle).orElseThrow();

        assertThat(cycles.positions(cycle)).containsExactlyInAnyOrder(
                new SettlementPosition(bank.code(), 1, 1, 300, 700),
                new SettlementPosition(otherBank.code(), 1, 1, 40, 0),
                new SettlementPosition("SETTLE", 2, 2, 340, -700));
        assertThat(postings(settled.journalEntryId())).containsExactlyInAnyOrder(
                "DUE-TO-" + bank.code() + "-" + currency + " 1000", "DUE-FROM-" + bank.code() + "-" + currency + " -300",
                "DUE-TO-" + otherBank.code() + "-" + currency + " 40", "DUE-FROM-" + otherBank.code() + "-" + currency + " -40",
                "SETTLEMENT-" + currency + " -700");
        for (StubParticipant each : List.of(bank, otherBank)) {
            assertThat(owed(each)).isZero();
            assertThat(owedBy(each)).isZero();
        }
        assertThat(jdbc.sql("SELECT state FROM incoming_payment WHERE id = ?").param(evenOut.id()).query(String.class).single())
                .isEqualTo("SETTLED");
        assertThat(jdbc.sql("SELECT string_agg(what, ',' ORDER BY id) FROM incoming_payment_event WHERE incoming_payment_id = ?")
                .param(evenOut.id()).query(String.class).single()).isEqualTo("CREDITED,SETTLED");
    }

    @Test
    void aBankThatOnlySentPaymentsPaysSettle() {
        String customer = fixtures.customer(currency, 0).code();
        long cycle = incoming.receive(instruction(bank.code(), customer, "3.00", currency)).settlementCycleId();
        clock.setTo(CUT_OFF);
        SettlementCycle settled = settlement.settle(cycle).orElseThrow();

        assertThat(cycles.positions(cycle)).containsExactlyInAnyOrder(
                new SettlementPosition(bank.code(), 0, 1, 300, -300), new SettlementPosition("SETTLE", 0, 1, 300, 300));
        assertThat(postings(settled.journalEntryId())).containsExactlyInAnyOrder(
                "DUE-FROM-" + bank.code() + "-" + currency + " -300", "SETTLEMENT-" + currency + " 300");
        assertThat(balance(accounts.settlement(currency))).isEqualTo(300);
    }

    /** What even amounts leave is no transfer, but the debts still have to be cleared by an entry. */
    @Test
    void evenAmountsAreSettledWithoutMoneyMoving() {
        String customer = fixtures.customer(currency, 0).code();
        long cycle = payments.cycleOf(payments.cleared(currency, bank, 300));
        incoming.receive(instruction(bank.code(), customer, "3.00", currency));
        clock.setTo(CUT_OFF);
        SettlementCycle settled = settlement.settle(cycle).orElseThrow();

        assertThat(postings(settled.journalEntryId())).hasSize(2);
        assertThat(balance(accounts.settlement(currency))).isZero();
        assertThat(owed(bank)).isZero();
        assertThat(owedBy(bank)).isZero();
    }

    /** S3: a millisecond, and the smallest step the clock can take, either side of the cut-off. */
    @ParameterizedTest
    @CsvSource({"-1000000, true", "-1, true", "0, false", "1000000, false"})
    void theCutOffDecidesTheCycleToTheInstant(long nanosAfterCutOff, boolean inTheClosingCycle) {
        long closing = payments.cycleOf(payments.cleared(currency, bank, 100));
        Payment payment = payments.routed(currency, bank, 30);

        clock.freezeAt(CUT_OFF.plusNanos(nanosAfterCutOff));
        payments.report(payment, bank, TransactionStatus.ACSC);

        long cycle = payments.cycleOf(payment);
        assertThat(cycle == closing).isEqualTo(inTheClosingCycle);
        SettlementCycle found = cycles.find(cycle).orElseThrow();
        assertThat(inTheClosingCycle ? found.closesAt() : found.opensAt()).isEqualTo(CUT_OFF);

        clock.setTo(CUT_OFF);
        settlement.settle(closing);
        assertThat(payments.state(payment.id())).isEqualTo(inTheClosingCycle ? PaymentState.SETTLED : PaymentState.CLEARED);
        assertThat(owed(bank)).isEqualTo(inTheClosingCycle ? 0 : 30);
    }

    /** S2. */
    @Test
    void settlingAgainPostsNothing() {
        long cycle = payments.cycleOf(payments.cleared(currency, bank, 500));
        clock.setTo(CUT_OFF);
        SettlementCycle first = settlement.settle(cycle).orElseThrow();
        long entries = settlementEntries(cycle);

        assertThat(settlement.settle(cycle)).contains(first);
        assertThat(settlement.settle(cycle)).contains(first);
        assertThat(cycles.due(clock.instant())).doesNotContain(cycle);

        assertThat(entries).isEqualTo(1);
        assertThat(settlementEntries(cycle)).isEqualTo(1);
        assertThat(balance(accounts.settlement(currency))).isEqualTo(-500);
        assertThat(cycles.positions(cycle)).hasSize(2);
    }

    @Test
    void manySettlersAtOncePostOneEntry() {
        long cycle = payments.cycleOf(payments.cleared(currency, bank, 500));
        clock.setTo(CUT_OFF);
        CountDownLatch together = new CountDownLatch(1);
        List<CompletableFuture<SettlementCycle>> settlers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            settlers.add(CompletableFuture.supplyAsync(() -> {
                await(together);
                return settlement.settle(cycle).orElseThrow();
            }, task -> Thread.ofVirtual().start(task)));
        }
        together.countDown();

        assertThat(settlers).extracting(CompletableFuture::join).extracting(SettlementCycle::journalEntryId)
                .doesNotContainNull().containsOnly(cycles.find(cycle).orElseThrow().journalEntryId());
        assertThat(settlementEntries(cycle)).isEqualTo(1);
        assertThat(balance(accounts.settlement(currency))).isEqualTo(-500);
    }

    /** The payment got its clearing time before the cut-off, but its transaction is still open after it. */
    @Test
    void settlingWaitsForAPaymentThatIsStillClearing() throws Exception {
        long cycle = payments.cycleOf(payments.cleared(currency, bank, 500));
        Payment slow = payments.routed(currency, bank, 60);
        CountDownLatch cleared = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        var clearing = CompletableFuture.runAsync(() -> tx.run(status -> {
            payments.report(slow, bank, TransactionStatus.ACSC);
            cleared.countDown();
            await(commit);
            return null;
        }), task -> Thread.ofVirtual().start(task));
        await(cleared);

        clock.setTo(CUT_OFF);
        var settling = CompletableFuture.supplyAsync(() -> settlement.settle(cycle), task -> Thread.ofVirtual().start(task));
        Await.until(() -> jdbc.sql("SELECT count(*) FROM pg_locks WHERE NOT granted").query(Long.class).single() > 0);
        assertThat(settling).isNotDone();
        commit.countDown();
        clearing.get(10, TimeUnit.SECONDS);
        settling.get(10, TimeUnit.SECONDS);

        assertThat(payments.state(slow.id())).isEqualTo(PaymentState.SETTLED);
        assertThat(cycles.positions(cycle)).contains(new SettlementPosition(bank.code(), 2, 0, 0, 560));
        assertThat(owed(bank)).isZero();
    }

    /** The other way round: while the cycle settles, a payment that arrives goes into the next one. */
    @Test
    void aPaymentThatClearsDuringSettlementGoesIntoTheNextCycle() throws Exception {
        long cycle = payments.cycleOf(payments.cleared(currency, bank, 500));
        Payment late = payments.routed(currency, bank, 60);
        clock.setTo(CUT_OFF);
        CountDownLatch settled = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        var settling = CompletableFuture.runAsync(() -> tx.run(status -> {
            settlement.settle(cycle);
            settled.countDown();
            await(commit);
            return null;
        }), task -> Thread.ofVirtual().start(task));
        await(settled);

        // A clock reading taken just before the cut-off, used just after.
        clock.freezeAt(CUT_OFF.minusMillis(1));
        var clearing = CompletableFuture.runAsync(() -> payments.report(late, bank, TransactionStatus.ACSC),
                task -> Thread.ofVirtual().start(task));
        Await.until(() -> jdbc.sql("SELECT count(*) FROM pg_locks WHERE NOT granted").query(Long.class).single() > 0);
        clock.setTo(CUT_OFF.plusMillis(1));
        commit.countDown();
        settling.get(10, TimeUnit.SECONDS);
        clearing.get(10, TimeUnit.SECONDS);

        assertThat(payments.cycleOf(late)).isNotEqualTo(cycle);
        assertThat(payments.state(late.id())).isEqualTo(PaymentState.CLEARED);
        assertThat(owed(bank)).isEqualTo(60);
    }

    @Test
    void aCrashLeavesTheCycleOpenAndTheNextRunSettlesIt() {
        Payment payment = payments.cleared(currency, bank, 500);
        long cycle = payments.cycleOf(payment);
        clock.setTo(CUT_OFF);
        crashes.crashAt(Point.BEFORE_SETTLEMENT_COMMIT);

        assertThatThrownBy(() -> settlement.settle(cycle)).isInstanceOf(SimulatedCrashes.Crash.class);

        assertThat(cycles.find(cycle).orElseThrow().settled()).isFalse();
        assertThat(cycles.positions(cycle)).isEmpty();
        assertThat(settlementEntries(cycle)).isZero();
        assertThat(payments.state(payment.id())).isEqualTo(PaymentState.CLEARED);
        assertThat(owed(bank)).isEqualTo(500);

        assertThat(cycles.due(clock.instant())).as("the next run finds it").contains(cycle);
        settlement.settle(cycle);
        assertThat(payments.state(payment.id())).isEqualTo(PaymentState.SETTLED);
        assertThat(settlementEntries(cycle)).isEqualTo(1);
    }

    @Test
    void aCycleCannotSettleBeforeItsCutOff() {
        long cycle = payments.cycleOf(payments.cleared(currency, bank, 500));
        clock.freezeAt(CUT_OFF.minusNanos(1));

        assertThat(cycles.due(clock.instant())).doesNotContain(cycle);
        assertThatThrownBy(() -> settlement.settle(cycle)).hasMessageContaining("is open until");

        clock.freezeAt(CUT_OFF);
        assertThat(cycles.due(clock.instant())).contains(cycle);
    }

    @Test
    void aQuietCycleSettlesWithoutAnEntry() {
        cycles.openCurrent(currency);
        cycles.openCurrent(currency);
        long cycle = jdbc.sql("SELECT id FROM settlement_cycle WHERE currency = ?").param(currency.getCurrencyCode())
                .query(Long.class).single();
        clock.setTo(CUT_OFF);

        SettlementCycle settled = settlement.settle(cycle).orElseThrow();

        assertThat(settled.settled()).isTrue();
        assertThat(settled.journalEntryId()).isNull();
        assertThat(cycles.positions(cycle)).isEmpty();
    }

    /** A-15. It used to run two queries for each cycle. Only open ones have a query of their own now. */
    @Test
    void theScreenReadsManyCyclesWithAFewQueries() {
        for (int day = 0; day < 6; day++) {
            clock.setTo(CUT_OFF.plus(Duration.ofDays(day)).minusSeconds(60));
            cycles.openCurrent(currency);
            long cycle = jdbc.sql("SELECT id FROM settlement_cycle WHERE currency = ? AND status = 'OPEN'").param(currency.getCurrencyCode())
                    .query(Long.class).single();
            clock.setTo(CUT_OFF.plus(Duration.ofDays(day)));
            settlement.settle(cycle).orElseThrow();
        }
        RestClient http = RestClient.create("http://localhost:" + port);
        String body = http.get().uri("/ops/settlement-cycles").retrieve().body(String.class);
        int open = body.split("\"status\":\"OPEN\"", -1).length - 1;
        assertThat(body.split("\"status\":\"SETTLED\"", -1).length - 1).isGreaterThanOrEqualTo(6);

        long before = meters.get("hikaricp.connections.usage").timer().count();
        http.get().uri("/ops/settlement-cycles").retrieve().toBodilessEntity();
        assertThat(meters.get("hikaricp.connections.usage").timer().count() - before).isEqualTo(3 + 2 * open);
    }

    /** Settle was down for days: the next cycle starts where the last one ended, so nothing falls between. */
    @Test
    void noTimeFallsBetweenTwoCycles() {
        payments.cleared(currency, bank, 10);
        clock.setTo(CUT_OFF.plus(Duration.ofDays(3)).plusSeconds(60));

        SettlementCycle next = cycles.find(payments.cycleOf(payments.cleared(currency, bank, 20))).orElseThrow();

        assertThat(next.opensAt()).isEqualTo(CUT_OFF);
        assertThat(next.closesAt()).isEqualTo(CUT_OFF.plus(Duration.ofDays(4)));
    }

    @Test
    void aRejectionAfterSettlementIsAConflictAndMovesNothing() {
        Payment payment = payments.cleared(currency, bank, 500);
        clock.setTo(CUT_OFF);
        settlement.settle(payments.cycleOf(payment));

        assertThat(payments.report(payment, bank, TransactionStatus.RJCT).result()).isEqualTo(StatusReportHandler.Result.CONFLICT);

        assertThat(payments.state(payment.id())).isEqualTo(PaymentState.SETTLED);
        assertThat(balance(accounts.settlement(currency))).isEqualTo(-500);
    }

    /** What the database refuses even if the code gets it wrong. */
    @Test
    void theDatabaseProtectsSettledCycles() {
        Payment payment = payments.cleared(currency, bank, 500);
        long cycle = payments.cycleOf(payment);
        clock.setTo(CUT_OFF);
        settlement.settle(cycle);
        long next = payments.cycleOf(payments.cleared(currency, bank, 1));
        JdbcClient owner = PostgresTestcontainer.ownerJdbcClient();

        assertThatThrownBy(() -> ledger.post(JournalEntryRequest.builder("SETTLEMENT", currency).reference("settlement:" + cycle)
                .debit(accounts.dueTo(bank.code(), currency), 1).credit(accounts.settlement(currency), 1).build()))
                .isInstanceOfSatisfying(LedgerException.class,
                        e -> assertThat(e.reason()).isEqualTo(LedgerException.Reason.DUPLICATE_ENTRY));
        assertThatThrownBy(() -> owner.sql("UPDATE payment SET settlement_cycle_id = ? WHERE id = ?")
                .params(next, payment.id()).update()).hasMessageContaining("already belongs to settlement cycle");
        assertThatThrownBy(() -> owner.sql("UPDATE settlement_cycle SET status = 'OPEN', settled_at = NULL, journal_entry_id = NULL WHERE id = ?")
                .param(cycle).update()).hasMessageContaining("can only be settled once");
        assertThatThrownBy(() -> owner.sql("UPDATE settlement_cycle SET closes_at = closes_at + interval '1 day' WHERE id = ?")
                .param(next).update()).hasMessageContaining("never moved");
        assertThatThrownBy(() -> owner.sql("DELETE FROM settlement_position WHERE cycle_id = ?").param(cycle).update())
                .hasMessageContaining("append only");
        assertThatThrownBy(() -> owner.sql("""
                        INSERT INTO payment (id, state, payer_account_id, creditor_agent, creditor_account, amount, currency,
                                             cleared_at, settlement_cycle_id)
                        SELECT gen_random_uuid(), 'CLEARED', payer_account_id, creditor_agent, creditor_account, amount, currency,
                               cleared_at, settlement_cycle_id FROM payment WHERE id = ?
                        """).param(payment.id()).update())
                .as("a settled cycle takes no more payments")
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("does not belong in settlement cycle");
    }

    private long owed(StubParticipant to) {
        return -balance(accounts.dueTo(to.code(), currency));
    }

    private long owedBy(StubParticipant from) {
        return balance(accounts.dueFrom(from.code(), currency));
    }

    private long balance(AccountId account) {
        return ledger.balance(account).ledgerAmount().minorUnits();
    }

    private long settlementEntries(long cycle) {
        return jdbc.sql("SELECT count(*) FROM journal_entry WHERE entry_type = 'SETTLEMENT' AND reference = ?")
                .param("settlement:" + cycle).query(Long.class).single();
    }

    private List<String> postings(long entry) {
        return jdbc.sql("SELECT a.code || ' ' || p.amount FROM posting p JOIN account a ON a.id = p.account_id WHERE p.journal_entry_id = ?")
                .param(entry).query(String.class).list();
    }

    private String lastTransition(Payment payment) {
        return jdbc.sql("SELECT from_state || '>' || to_state || ' ' || cause FROM payment_transition WHERE payment_id = ? ORDER BY id DESC LIMIT 1")
                .param(payment.id()).query(String.class).single();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("waited too long");
            }
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
