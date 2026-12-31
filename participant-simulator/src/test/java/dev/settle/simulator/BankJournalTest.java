package dev.settle.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.TransactionStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** What the bank still knows after it is started again on the same journal. */
class BankJournalTest {

    @TempDir
    Path directory;

    Path file;

    @BeforeEach
    void setUp() {
        file = directory.resolve("bank.jsonl");
    }

    @Test
    void creditsAndDecisionsSurviveARestart() {
        SimulatedBank before = bank();
        before.receive(instruction("m-1", null));
        var decision = before.process("m-1", null);

        SimulatedBank after = bank();

        assertThat(after.balanceOf("B-1")).contains(1_000L);
        assertThat(after.statusOf("m-1")).contains(decision);
        assertThat(after.receive(instruction("m-1", null))).as("still a duplicate").isFalse();
        assertThat(after.process("m-1", null)).isEqualTo(decision);
        assertThat(after.balanceOf("B-1")).contains(1_000L);
    }

    @Test
    void anInstructionReceivedButNotDecidedIsStillPendingAfterARestart() {
        bank().receive(instruction("m-1", null));

        SimulatedBank after = bank();

        assertThat(after.undecided()).containsExactly("m-1");
        assertThat(after.statusOf("m-1").orElseThrow().transactionStatus()).isEqualTo(TransactionStatus.PDNG);
        assertThat(after.balanceOf("B-1")).contains(0L);
    }

    @Test
    void sentPaymentsAndTheirOutcomesSurviveARestart() {
        SimulatedBank before = bank();
        for (String id : List.of("p-1", "p-2", "p-3", "p-4")) {
            assertThat(before.send(outgoing(id, null))).isTrue();
        }
        before.concluded("p-1", SimulatedBank.report(outgoing("p-1", null), TransactionStatus.ACSC, null, null));
        before.concluded("p-2", SimulatedBank.report(outgoing("p-2", null), TransactionStatus.RJCT, "AC01", null));
        before.concluded("p-3", null);

        SimulatedBank after = bank();

        assertThat(after.balanceOf("B-1")).as("only the credited one cost the customer anything").contains(-1_000L);
        assertThat(after.unanswered()).extracting(CreditTransferInstruction::messageId).containsExactly("p-4");
        assertThat(after.send(outgoing("p-1", null))).as("still known").isFalse();
        assertThat(List.of("p-1", "p-2", "p-3", "p-4")).extracting(id -> after.sent(id).orElseThrow().state().name())
                .containsExactly("CREDITED", "REJECTED", "NOT_RECEIVED", "SENT");
        assertThat(after.bookedBetween(Instant.EPOCH, Instant.now())).isEqualTo(before.bookedBetween(Instant.EPOCH, Instant.now()));
        assertThat(after.bookedBetween(Instant.EPOCH, Instant.now()).orElseThrow()).singleElement()
                .satisfies(entry -> assertThat(entry.creditDebitIndicator()).isEqualTo("DBIT"));
    }

    @Test
    void theFirstAnswerAboutASentPaymentCounts() {
        SimulatedBank bank = bank();
        bank.send(outgoing("p-1", null));
        var accepted = SimulatedBank.report(outgoing("p-1", null), TransactionStatus.ACSC, null, null);
        bank.concluded("p-1", accepted);
        bank.concluded("p-1", accepted);
        bank.concluded("p-1", null);

        assertThat(bank.balanceOf("B-1")).contains(-1_000L);
        assertThat(bank.sent("p-1").orElseThrow().outcome().report()).isEqualTo(accepted);
    }

    @Test
    void aLineCutShortByTheCrashIsDropped() throws Exception {
        SimulatedBank before = bank();
        before.receive(instruction("m-1", null));
        before.process("m-1", null);
        Files.writeString(file, "{\"received\":{\"messageId\":\"m-2\",", StandardOpenOption.APPEND);

        SimulatedBank after = bank();
        assertThat(after.statusOf("m-2")).isEmpty();
        after.receive(instruction("m-3", null));
        after.process("m-3", null);

        assertThat(bank().balanceOf("B-1")).contains(2_000L);
    }

    @Test
    void anExpiredInstructionIsRefusedAndNeverCredited() {
        SimulatedBank bank = bank();

        assertThat(bank.receive(instruction("m-1", Instant.now().minusMillis(1)))).isTrue();

        assertThat(bank.statusOf("m-1").orElseThrow())
                .satisfies(r -> assertThat(r.transactionStatus()).isEqualTo(TransactionStatus.RJCT))
                .satisfies(r -> assertThat(r.statusReason()).isEqualTo("TM01"));
        assertThat(bank.balanceOf("B-1")).contains(0L);
        assertThat(bank().statusOf("m-1")).isEqualTo(bank.statusOf("m-1"));
    }

    /** Settle asks until it gets an answer, so a restart in between must not change what the bank booked. */
    @Test
    void theStatementIsTheSameAfterARestart() {
        Instant from = Instant.now();
        SimulatedBank before = bank();
        before.receive(instruction("m-1", null));
        before.process("m-1", null);
        before.receive(instruction("m-2", null));
        before.process("m-2", "NARR"); // rejected, so nothing was booked
        before.receive(instruction("m-3", null));
        Instant to = Instant.now();

        var booked = before.bookedBetween(from, to).orElseThrow();

        assertThat(booked).singleElement().satisfies(entry -> {
            assertThat(entry.originalMessageId()).isEqualTo("m-1");
            assertThat(entry.originalEndToEndId()).isEqualTo("pay-m-1");
            assertThat(entry.amount()).isEqualTo("10.00");
        });
        assertThat(bank().bookedBetween(from, to)).contains(booked);
    }

    @Test
    void aStatementCoversItsPeriodFromTheStartUpToButNotIncludingTheEnd() {
        SimulatedBank bank = bank();
        bank.receive(instruction("m-1", null));
        Instant booked = bank.process("m-1", null).creationDateTime();

        assertThat(bank.bookedBetween(booked, booked.plusNanos(1)).orElseThrow()).hasSize(1);
        assertThat(bank.bookedBetween(booked.minusSeconds(1), booked).orElseThrow()).isEmpty();
        assertThat(bank.bookedBetween(booked.plusNanos(1), booked.plusNanos(2)).orElseThrow()).isEmpty();
    }

    @Test
    void thereIsNoStatementWhileMoreCouldStillBeBooked() {
        assertThat(bank().bookedBetween(Instant.now(), Instant.now().plusSeconds(60))).isEmpty();
    }

    private SimulatedBank bank() {
        var properties = new SimulatorProperties("SIMA", null, null, List.of("B-1"), file, null, null, null, null, null);
        return new SimulatedBank(properties, new BankJournal(properties, JsonMapper.builder().build()));
    }

    private static CreditTransferInstruction outgoing(String messageId, Instant expiry) {
        return new CreditTransferInstruction(messageId, Instant.now(), "pay-" + messageId, "10.00", "ZAR", "Bob",
                "B-1", "SIMA", "Alice", "CUST-1", "SETTLE", null, expiry);
    }

    private static CreditTransferInstruction instruction(String messageId, Instant expiry) {
        return new CreditTransferInstruction(messageId, Instant.now(), "pay-" + messageId, "10.00", "ZAR", "Alice",
                "CUST-1", "SETTLE", "Bob", "B-1", "SIMA", null, expiry);
    }
}
