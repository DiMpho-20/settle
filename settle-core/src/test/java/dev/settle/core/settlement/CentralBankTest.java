package dev.settle.core.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.centralbank.CentralBank;
import dev.settle.core.centralbank.SimulatedCentralBank;
import dev.settle.core.centralbank.SimulatedCentralBank.Scenario;
import dev.settle.core.faults.FaultPoints.Point;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.payments.InternalAccounts;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentState;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.ClearedPayments;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.SimulatedCrashes;
import dev.settle.core.support.StubParticipant;
import dev.settle.messages.TransactionStatus;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** A cycle is settled when the central bank has said so, and its money moves once whatever becomes of the answer. */
@IntegrationTest
@Import(ClearedPayments.class)
class CentralBankTest {

    static final Instant CUT_OFF = Instant.parse("2032-03-10T15:00:00Z");

    @LocalServerPort int port;
    @Autowired Settlement settlement;
    @Autowired SettlementCycles cycles;
    @Autowired SettlementInstructions instructions;
    @Autowired SimulatedCentralBank centralBank;
    @Autowired ClearedPayments payments;
    @Autowired ParticipantRegistry participants;
    @Autowired InternalAccounts accounts;
    @Autowired Ledger ledger;
    @Autowired SimulatedCrashes crashes;
    @Autowired MutableClock clock;
    @Autowired JdbcClient jdbc;

    Currency currency;
    StubParticipant bank;
    Payment payment;
    long cycle;

    @BeforeEach
    void aClosedCycleWithOnePayment() {
        currency = payments.unusedCurrency();
        bank = StubParticipant.start();
        participants.upsert(bank.code(), "Bank", bank.baseUrl());
        clock.setTo(CUT_OFF.minusSeconds(3600));
        payment = payments.cleared(currency, bank, 1_000);
        cycle = payments.cycleOf(payment);
        clock.setTo(CUT_OFF);
    }

    @AfterEach
    void tearDown() {
        centralBank.behave(Scenario.NORMAL, 0);
        crashes.disarm();
        clock.reset();
        bank.close();
    }

    @Test
    void itsConfirmationSettlesTheCycle() {
        assertThat(settlement.settle(cycle).orElseThrow().settled()).isTrue();

        assertThat(instructions.find(cycle).orElseThrow()).satisfies(instruction -> {
            assertThat(instruction.state()).isEqualTo(SettlementInstructions.State.CONFIRMED);
            assertThat(instruction.attempts()).isZero();
        });
        assertThat(moved(bank.code())).isEqualTo(1_000);
        assertThat(moved("SETTLE")).isEqualTo(-1_000);
    }

    @ParameterizedTest
    @CsvSource({"LOSE_ANSWER, its answer was lost, ASKING", "STAY_SILENT, it did not answer, ASKING",
            "REFUSE, SETTLE does not have enough money at the central bank, REFUSED"})
    void withoutAConfirmationNothingIsSettledAndItIsAskedAgain(Scenario scenario, String problem, SettlementInstructions.State state) {
        centralBank.behave(scenario, 2);

        for (int attempt = 1; attempt <= 2; attempt++) {
            SettlementCycle open = settlement.settle(cycle).orElseThrow();
            assertThat(open.settled()).isFalse();
            assertThat(open.closed()).isTrue();
            assertThat(payments.state(payment.id())).as("the bank has not been paid").isEqualTo(PaymentState.CLEARED);
            assertThat(balance(accounts.dueTo(bank.code(), currency))).as("so it is still owed").isEqualTo(-1_000);
            assertThat(instructions.find(cycle).orElseThrow()).satisfies(instruction -> assertThat(instruction.problem()).isEqualTo(problem));
            assertThat(instructions.find(cycle).orElseThrow().state()).isEqualTo(state);
            assertThat(instructions.find(cycle).orElseThrow().attempts()).isEqualTo(attempt);
            assertThat(moved(bank.code())).isEqualTo(scenario == Scenario.LOSE_ANSWER ? 1_000 : 0);
        }

        assertThat(settlement.settle(cycle).orElseThrow().settled()).isTrue();
        assertThat(moved(bank.code())).as("once, however often it was asked").isEqualTo(1_000);
        assertThat(balance(accounts.dueTo(bank.code(), currency))).isZero();
        assertThat(balance(accounts.settlement(currency))).isEqualTo(-1_000);
    }

    /** Between the two books. The central bank has moved the money and Settle knows nothing of it. */
    @ParameterizedTest
    @CsvSource({"AFTER_CENTRAL_BANK_ANSWER", "BEFORE_SETTLEMENT_COMMIT"})
    void aCrashAfterTheConfirmationMovesTheMoneyOnce(Point point) {
        crashes.crashAt(point);
        assertThatThrownBy(() -> settlement.settle(cycle)).isInstanceOf(SimulatedCrashes.Crash.class);
        assertThat(moved(bank.code())).isEqualTo(1_000);
        assertThat(cycles.find(cycle).orElseThrow().settled()).isFalse();

        assertThat(settlement.settle(cycle).orElseThrow().settled()).isTrue();

        assertThat(moved(bank.code())).isEqualTo(1_000);
    }

    @Test
    void manyInstancesAskingAtOnceMoveTheMoneyOnce() {
        List<SettlementCycle> settled = IntStream.range(0, 8)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> settlement.settle(cycle).orElseThrow(), r -> Thread.ofVirtual().start(r)))
                .toList().stream().map(CompletableFuture::join).toList();
        assertThat(settled).allMatch(SettlementCycle::settled);
        assertThat(moved(bank.code())).isEqualTo(1_000);
    }

    @Test
    void theNextAttemptsComeLessAndLessOften() {
        centralBank.behave(Scenario.STAY_SILENT, 100);
        settlement.settle(cycle);
        assertThat(cycles.due(CUT_OFF.plusSeconds(3))).doesNotContain(cycle);
        assertThat(cycles.due(CUT_OFF.plusSeconds(8))).contains(cycle);
        for (int i = 0; i < 8; i++) {
            settlement.settle(cycle);
        }
        Instant now = clock.instant();
        assertThat(cycles.due(now.plusSeconds(50))).doesNotContain(cycle);
        assertThat(cycles.due(now.plusSeconds(61))).as("a minute is the longest pause").contains(cycle);
    }

    /** A-17. An instance whose clock is behind still has the time of the closed cycle, which takes nothing more. */
    @Test
    void aPaymentThatClearsOnASlowerClockGoesIntoTheNextCycle() {
        centralBank.behave(Scenario.STAY_SILENT, 1);
        settlement.settle(cycle);
        clock.setTo(CUT_OFF.minusSeconds(60));

        Payment late = payments.cleared(currency, bank, 500);

        assertThat(payments.cycleOf(late)).isNotEqualTo(cycle);
        assertThat(jdbc.sql("SELECT cleared_at FROM payment WHERE id = ?").param(late.id()).query((rs, row) -> rs.getTimestamp(1).toInstant()).single())
                .isEqualTo(CUT_OFF);
        clock.setTo(CUT_OFF);
        settlement.settle(cycle);
        clock.setTo(CUT_OFF.minusSeconds(60));
        assertThat(payments.cycleOf(payments.cleared(currency, bank, 5))).as("also after it was settled").isEqualTo(payments.cycleOf(late));
    }

    @Test
    void theCentralBankRefusesOtherAmountsUnderAUsedReference() {
        String reference = "settlement:test-" + UUID.randomUUID();
        // Not a cycle of Settle, so it is taken away again with the transaction.
        assertThatThrownBy(() -> new CentralBank.Request(reference, currency, Map.of("A", 5L, "B", -4L))).isInstanceOf(IllegalArgumentException.class);
        settlement.settle(cycle);
        assertThatThrownBy(() -> centralBank.settle(new CentralBank.Request("settlement:" + cycle, currency, Map.of(bank.code(), 999L, "SETTLE", -999L))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("cannot be settled with");
    }

    /** V28, for a mistake in the code above it. */
    @Test
    void theDatabaseSettlesNothingWithoutAConfirmation() {
        centralBank.behave(Scenario.REFUSE, 1);
        settlement.settle(cycle);
        long entry = jdbc.sql("SELECT min(id) FROM journal_entry").query(Long.class).single();
        assertThatThrownBy(() -> jdbc.sql("UPDATE settlement_cycle SET status = 'SETTLED', settled_at = now(), journal_entry_id = ? WHERE id = ?").params(entry, cycle).update())
                .hasMessageContaining("the central bank has not confirmed");
        assertThatThrownBy(() -> jdbc.sql("UPDATE settlement_cycle SET closed_at = NULL WHERE id = ?").param(cycle).update()).hasMessageContaining("stays closed");
        settlement.settle(cycle);
        assertThatThrownBy(() -> jdbc.sql("UPDATE settlement_instruction SET state = 'ASKING', confirmed_at = NULL WHERE cycle_id = ?").param(cycle).update())
                .hasMessageContaining("is confirmed and cannot be changed");
        assertThatThrownBy(() -> jdbc.sql("UPDATE central_bank_position SET net_amount = 0").update()).hasMessageContaining("permission denied");
    }

    @Test
    void anOperatorMakesItFailAndSeesWhatItSaid() {
        RestClient http = RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        for (String wrong : List.of("{}", "{\"scenario\":\"REFUSE\",\"requests\":0}", "{\"scenario\":\"REFUSE\",\"requests\":101}", "{\"scenario\":\"EXPLODE\"}")) {
            assertThat(http.put().uri("/sim/central-bank/behaviour").contentType(MediaType.APPLICATION_JSON).body(wrong).retrieve().toBodilessEntity().getStatusCode().value())
                    .as(wrong).isEqualTo(400);
        }
        assertThat(http.put().uri("/sim/central-bank/behaviour").contentType(MediaType.APPLICATION_JSON).body("{\"scenario\":\"REFUSE\"}").retrieve().body(Map.class))
                .containsEntry("scenario", "REFUSE").containsEntry("requests", 1);
        settlement.settle(cycle);

        assertThat(centralBankOf(http)).containsEntry("state", "REFUSED").containsEntry("attempts", 1).containsEntry("confirmedAt", null)
                .containsEntry("problem", "SETTLE does not have enough money at the central bank");
        assertThat(http.get().uri("/sim/central-bank").retrieve().body(Map.class)).containsEntry("scenario", "NORMAL");

        settlement.settle(cycle);
        assertThat(centralBankOf(http)).containsEntry("state", "CONFIRMED").containsEntry("problem", null).containsEntry("nextAttemptAt", null);
        assertThat(http.get().uri("/sim/central-bank").retrieve().body(String.class)).contains("{\"bankCode\":\"" + bank.code() + "\",\"currency\":\"" + currency + "\",\"moved\":\"10.00\",\"settlements\":1}");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> centralBankOf(RestClient http) {
        return (Map<String, Object>) http.get().uri("/ops/settlement-cycles/" + cycle).retrieve().body(Map.class).get("centralBank");
    }

    private long moved(String code) {
        return centralBank.holdings().stream().filter(holding -> holding.bankCode().equals(code) && holding.currency().equals(currency))
                .mapToLong(SimulatedCentralBank.Holding::moved).sum();
    }

    private long balance(AccountId account) {
        return ledger.balance(account).ledgerAmount().minorUnits();
    }
}
