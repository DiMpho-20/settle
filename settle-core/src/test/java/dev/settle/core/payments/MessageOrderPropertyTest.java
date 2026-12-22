package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Money;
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
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * P1, P3, P4 and P5 under random event orders. Each run sends payments through a random mix of
 * new, repeated and contradictory reports, enquiries and passing deadlines, next to a model that
 * knows one rule: the first final statement decides and nothing changes it. Each run prints its
 * seed; set the system property {@code settle.seed} to replay a failure.
 */
@IntegrationTest
class MessageOrderPropertyTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @Autowired PaymentService payments;
    @Autowired PaymentResolver resolver;
    @Autowired StatusReportHandler reports;
    @Autowired InstructionLog instructions;
    @Autowired ParticipantRegistry participants;
    @Autowired LedgerFixtures fixtures;
    @Autowired MutableClock clock;

    @AfterEach
    void resetClock() {
        clock.reset();
    }

    @RepeatedTest(5)
    void firstFinalStatementDecidesWhateverTheOrder() {
        long seed = Long.getLong("settle.seed", System.nanoTime());
        System.out.println("MessageOrderPropertyTest seed=" + seed);
        Random random = new Random(seed);
        clock.reset();

        try (StubParticipant bank = StubParticipant.start()) {
            participants.upsert(bank.code(), "Stub bank", bank.baseUrl());
            for (int p = 0; p < 8; p++) {
                runOne(random, bank, seed);
            }
        }
    }

    private void runOne(Random random, StubParticipant bank, long seed) {
        Account payer = fixtures.customer(ZAR, 1_000);
        boolean acknowledged = random.nextBoolean();
        bank.respondWith(acknowledged ? 202 : 500).answerEnquiries(503, id -> "");
        Payment payment = payments.submit(SubmitPayment.offUs(payer.id(), new Beneficiary(bank.code(), "B-1", null),
                Money.of(100, ZAR), null));
        Await.until(() -> state(payment) == (acknowledged ? PaymentState.ROUTED : PaymentState.UNKNOWN));
        String messageId = instructions.forPayment(payment.id()).orElseThrow().messageId().toString();

        List<String> history = new ArrayList<>();
        List<PaymentStatusReport> sent = new ArrayList<>();
        PaymentState decided = null;
        boolean received = acknowledged;
        Duration elapsed = Duration.ZERO;
        for (int step = 0; step < 12; step++) {
            switch (random.nextInt(5)) {
                case 0, 1 -> {
                    var status = TransactionStatus.values()[random.nextInt(3)];
                    var report = new PaymentStatusReport("RPT-" + UUID.randomUUID(), Instant.now(), messageId,
                            payment.id().toString(), status, status == TransactionStatus.RJCT ? "NARR" : null, null);
                    sent.add(report);
                    reports.handle(bank.code(), report, "{}");
                    decided = decided != null ? decided : outcome(status);
                    received = true;
                    history.add("report " + status);
                }
                case 2 -> {
                    if (!sent.isEmpty()) {
                        PaymentStatusReport again = sent.get(random.nextInt(sent.size()));
                        assertThat(reports.handle(bank.code(), again, "{}").result())
                                .isEqualTo(StatusReportHandler.Result.DUPLICATE);
                        history.add("repeat " + again.transactionStatus());
                    }
                }
                case 3 -> {
                    Duration jump = Duration.ofSeconds(random.nextInt(40));
                    clock.advance(jump);
                    elapsed = elapsed.plus(jump);
                    history.add("wait " + jump);
                }
                default -> {
                    bank.neverReceivedAnything();
                    long before = enquiriesAbout(bank, messageId);
                    while (resolver.sweep() > 0) { }
                    boolean asked = enquiriesAbout(bank, messageId) > before;
                    // "Never received" is final only past expiry (20s) plus margin (5s), and never
                    // once an acknowledgement or a report showed that the bank has it.
                    if (decided == null && asked && !received && elapsed.toSeconds() >= 25) {
                        decided = PaymentState.REVERSED;
                    }
                    history.add("enquire");
                }
            }
            PaymentState actual = state(payment);
            String context = "seed %d, acknowledged %s, %s".formatted(seed, acknowledged, history);
            if (decided == null) {
                assertThat(actual).as(context).isIn(PaymentState.ROUTED, PaymentState.UNKNOWN);
            } else {
                assertThat(actual).as(context).isEqualTo(decided);
            }
            assertThat(fixtures.holderBalance(payer)).as(context)
                    .isEqualTo(actual == PaymentState.REVERSED ? 1_000 : 900);
        }
    }

    private static long enquiriesAbout(StubParticipant bank, String messageId) {
        return bank.enquiries().stream().filter(messageId::equals).count();
    }

    private static PaymentState outcome(TransactionStatus status) {
        return switch (status) {
            case ACSC -> PaymentState.CLEARED;
            case RJCT -> PaymentState.REVERSED;
            case PDNG -> null;
        };
    }

    private PaymentState state(Payment payment) {
        return payments.find(payment.id()).orElseThrow().state();
    }
}
