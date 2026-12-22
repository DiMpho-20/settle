package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.faults.FaultPoints.Point;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Money;
import dev.settle.core.outbox.Outbox;
import dev.settle.core.outbox.OutboxEvent;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.SimulatedCrashes;
import dev.settle.core.support.StubParticipant;
import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

/**
 * One payment at a time through a random sequence of network faults, crashes, retries, enquiries,
 * reports and passing time. The bank here is honest: it credits an instruction once, refuses it
 * after its expiry, and answers truthfully when it can be reached. When the faults stop, Settle
 * and the bank must agree on whether the beneficiary was paid.
 *
 * <p>Unlike {@code ChaosTest} each step finishes before the next begins, so a seed replays the
 * same run: {@code -Dtest=PaymentLifecyclePropertyTest -Dsettle.seed=...}.
 */
@IntegrationTest
class PaymentLifecyclePropertyTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final int STEPS = 20;

    enum Network { WORKS, LOSES_INSTRUCTIONS, LOSES_ANSWERS, DELAYS_INSTRUCTIONS }

    @Autowired PaymentService payments;
    @Autowired InstructionRelay relay;
    @Autowired PaymentResolver resolver;
    @Autowired StatusReportHandler reports;
    @Autowired Outbox outbox;
    @Autowired ParticipantRegistry participants;
    @Autowired LedgerFixtures fixtures;
    @Autowired SimulatedCrashes crashes;
    @Autowired MutableClock clock;
    @Autowired JsonMapper json;

    @AfterEach
    void reset() {
        crashes.disarm();
        clock.reset();
    }

    @RepeatedTest(10)
    void settleAndTheBankAgreeOnceTheFaultsStop() {
        long seed = Long.getLong("settle.seed", System.nanoTime());
        System.out.println("PaymentLifecyclePropertyTest seed=" + seed);
        Random random = new Random(seed);
        for (int i = 0; i < 10; i++) {
            clock.reset();
            crashes.disarm();
            runOne(random, "seed " + seed + ", payment " + i);
        }
    }

    private void runOne(Random random, String run) {
        Account payer = fixtures.customer(ZAR, 1_000);
        List<String> history = new ArrayList<>();
        try (StubParticipant stub = StubParticipant.start()) {
            HonestBank bank = new HonestBank(stub, random.nextInt(4) > 0);
            participants.upsert(stub.code(), "Honest bank", stub.baseUrl());

            bank.network = pick(random, Network.values());
            Point early = pick(random, Point.AFTER_ACCEPT_COMMIT, Point.BEFORE_SEND, Point.AFTER_SEND,
                    Point.AFTER_ATTEMPT_RECORDED);
            boolean crashesAtOnce = random.nextInt(3) == 0;
            if (crashesAtOnce) {
                crashes.crashAt(early);
            }
            history.add("pay with network " + bank.network + (crashesAtOnce ? ", crash at " + early : ""));
            Payment payment = payments.submit(SubmitPayment.offUs(payer.id(),
                    new Beneficiary(stub.code(), "B-1", null), Money.of(100, ZAR), null));
            Await.until(() -> crashesAtOnce ? crashes.happened() : firstAttemptIsOver(payment));

            for (int step = 0; step < STEPS; step++) {
                history.add(step(random, bank));
                assertThat(fixtures.holderBalance(payer)).as("%s: %s", run, history)
                        .isEqualTo(state(payment) == PaymentState.REVERSED ? 1_000 : 900);
            }

            history.add("faults stop");
            crashes.disarm();
            bank.network = Network.WORKS;
            bank.answersEnquiries = true;
            bank.deliverDelayed();
            for (int i = 0; i < 40 && (state(payment).isInFlight() || event(payment).status() == OutboxEvent.Status.PENDING); i++) {
                clock.advance(Duration.ofSeconds(5));
                relay.poll();
                resolver.sweep();
            }

            boolean credited = bank.credits > 0;
            assertThat(state(payment)).as("%s: %s", run, history)
                    .isEqualTo(credited ? PaymentState.CLEARED : PaymentState.REVERSED);
            assertThat(bank.credits).as("%s: %s", run, history).isLessThanOrEqualTo(1);
            assertThat(event(payment).status()).as("%s: %s", run, history).isNotEqualTo(OutboxEvent.Status.PENDING);
        }
    }

    private String step(Random random, HonestBank bank) {
        switch (random.nextInt(8)) {
            case 0 -> {
                bank.network = pick(random, Network.values());
                return "network " + bank.network;
            }
            case 1 -> {
                bank.answersEnquiries = random.nextBoolean();
                return "bank answers enquiries: " + bank.answersEnquiries;
            }
            case 2 -> {
                Duration pause = Duration.ofSeconds(random.nextInt(12));
                clock.advance(pause);
                return "wait " + pause.toSeconds() + "s";
            }
            case 3 -> {
                relay.poll();
                return "relay runs";
            }
            case 4 -> {
                resolver.sweep();
                return "resolver runs";
            }
            case 5 -> {
                bank.deliverDelayed();
                return "delayed instructions arrive";
            }
            case 6 -> {
                return bank.report(random);
            }
            default -> {
                Point point = pick(random, Point.BEFORE_SEND, Point.AFTER_SEND, Point.AFTER_ATTEMPT_RECORDED);
                crashes.crashAt(point);
                relay.poll();
                crashes.disarm();
                return "relay runs and crashes at " + point + ", if it gets there";
            }
        }
    }

    private boolean firstAttemptIsOver(Payment payment) {
        // The event and the payment change in one transaction, so a result shows on the payment.
        return event(payment).attempts() == 1 && state(payment) != PaymentState.ACCEPTED;
    }

    /** The truth about one bank: what reached it, what it decided and what it still has to say. */
    private final class HonestBank {

        private final StubParticipant stub;
        private final boolean accepts;
        private final List<CreditTransferInstruction> delayed = new ArrayList<>();
        private volatile Network network = Network.WORKS;
        private volatile boolean answersEnquiries = true;
        private volatile PaymentStatusReport decision;
        private volatile int credits;

        HonestBank(StubParticipant stub, boolean accepts) {
            this.stub = stub;
            this.accepts = accepts;
            stub.onInstruction(this::arrive).answerEnquiries(200, this::answer);
        }

        private synchronized int arrive(String body) {
            CreditTransferInstruction instruction = json.readValue(body, CreditTransferInstruction.class);
            return switch (network) {
                case WORKS -> {
                    receive(instruction);
                    yield 202;
                }
                case LOSES_ANSWERS -> {
                    receive(instruction);
                    yield 504;
                }
                case LOSES_INSTRUCTIONS -> 504;
                case DELAYS_INSTRUCTIONS -> {
                    delayed.add(instruction);
                    yield 504;
                }
            };
        }

        synchronized void deliverDelayed() {
            delayed.forEach(this::receive);
            delayed.clear();
        }

        private void receive(CreditTransferInstruction instruction) {
            if (decision != null) {
                assertThat(instruction.messageId()).as("one instruction per payment").isEqualTo(decision.originalMessageId());
                return;
            }
            boolean credit = accepts && !instruction.expiredAt(clock.instant());
            credits += credit ? 1 : 0;
            decision = new PaymentStatusReport("RPT-" + UUID.randomUUID(), clock.instant(), instruction.messageId(),
                    instruction.endToEndId(), credit ? TransactionStatus.ACSC : TransactionStatus.RJCT,
                    credit ? null : "NARR", null);
        }

        private synchronized String answer(String messageId) {
            if (!answersEnquiries) {
                stub.enquiryStatus(503);
                return "";
            }
            stub.enquiryStatus(decision == null ? 404 : 200);
            return decision == null ? "{\"originalMessageId\":\"" + messageId + "\"}" : json.writeValueAsString(decision);
        }

        /** Sends the report again or for the first time, and sometimes crashes Settle while it is applied. */
        String report(Random random) {
            boolean crash = random.nextInt(3) == 0;
            if (decision == null) {
                return "nothing to report";
            }
            if (crash) {
                crashes.crashAt(Point.BEFORE_REPORT_COMMIT);
            }
            try {
                reports.handle(stub.code(), decision, "{}");
                return "report " + decision.transactionStatus();
            } catch (SimulatedCrashes.Crash e) {
                return "report " + decision.transactionStatus() + ", crash before it commits";
            } finally {
                crashes.disarm();
            }
        }
    }

    @SafeVarargs
    private static <T> T pick(Random random, T... options) {
        return options[random.nextInt(options.length)];
    }

    private OutboxEvent event(Payment payment) {
        return outbox.forPayment(payment.id()).orElseThrow();
    }

    private PaymentState state(Payment payment) {
        return payments.find(payment.id()).orElseThrow().state();
    }
}
