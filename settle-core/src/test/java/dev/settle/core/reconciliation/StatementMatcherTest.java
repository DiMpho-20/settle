package dev.settle.core.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.reconciliation.StatementMatcher.Finding;
import dev.settle.core.reconciliation.StatementMatcher.Known;
import dev.settle.core.reconciliation.StatementMatcher.Line;
import dev.settle.core.reconciliation.StatementMatcher.Result;
import dev.settle.core.reconciliation.StatementMatcher.Rule;
import dev.settle.core.reconciliation.StatementMatcher.Waiting;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

class StatementMatcherTest {

    static final long CYCLE = 7;

    private long nextLine = 1;

    @Test
    void aLineWithTheSameInstructionAmountAndAccountMatches() {
        Known payment = settled(100);
        Line line = lineFor(payment);

        assertThat(match(List.of(line), payment)).containsExactly(
                new Finding(Result.MATCHED, line.id(), payment.paymentId(), Rule.MESSAGE_ID, "same amount and account"));
    }

    @Test
    void aLineWithoutAKnownInstructionIsTiedByThePaymentReference() {
        Known payment = settled(100);
        Line line = new Line(1, "garbled", payment.paymentId().toString(), 100, "B-1");

        assertThat(match(List.of(line), payment)).singleElement().satisfies(finding -> {
            assertThat(finding.result()).isEqualTo(Result.MATCHED);
            assertThat(finding.rule()).isEqualTo(Rule.END_TO_END_ID);
        });
    }

    @Test
    void aPaymentClearedInAnotherCycleMatchesAndSaysSo() {
        Known payment = known(100, "CLEARED", CYCLE + 1, false, null);

        assertThat(match(List.of(lineFor(payment)), payment)).singleElement().satisfies(finding -> {
            assertThat(finding.result()).isEqualTo(Result.MATCHED);
            assertThat(finding.reason()).contains("cleared in settlement cycle 8");
        });
    }

    @Test
    void differencesAreNamedAndThePaymentIsNotAlsoMissing() {
        Known amount = settled(100);
        Known account = settled(200);
        Known refunded = known(300, "REVERSED", null, false, null);
        Known unknown = known(400, "UNKNOWN", null, false, null);
        List<Line> lines = List.of(
                new Line(1, amount.messageId(), null, 101, "B-1"),
                new Line(2, account.messageId(), null, 200, "B-2"),
                lineFor(refunded), lineFor(unknown));

        assertThat(results(match(lines, amount, account, refunded, unknown))).containsExactlyInAnyOrder(
                Result.AMOUNT_MISMATCH, Result.WRONG_ACCOUNT, Result.REFUNDED_HERE, Result.NOT_CLEARED_HERE);
    }

    @Test
    void ofTwoLinesTheOneThatAgreesIsTheRealOneWhateverTheOrder() {
        Known payment = settled(100);
        Line wrong = new Line(1, payment.messageId(), null, 999, "B-1");
        Line right = new Line(2, payment.messageId(), null, 100, "B-1");

        for (List<Line> order : List.of(List.of(wrong, right), List.of(right, wrong))) {
            assertThat(match(order, payment)).extracting(Finding::lineId, Finding::result).containsExactlyInAnyOrder(
                    org.assertj.core.groups.Tuple.tuple(2L, Result.MATCHED),
                    org.assertj.core.groups.Tuple.tuple(1L, Result.DUPLICATE_LINE));
        }
    }

    @Test
    void aPaymentListedOnAnEarlierStatementIsADuplicateIfListedAgainAndNotMissingIfNot() {
        Known payment = known(100, "SETTLED", CYCLE, true, null);

        assertThat(match(List.of(), payment)).isEmpty();
        assertThat(results(match(List.of(lineFor(payment)), payment))).containsExactly(Result.DUPLICATE_LINE);
    }

    @Test
    void aLineThatWaitedForThePaymentIsMatchedWhenThePaymentsCycleComes() {
        Known payment = known(100, "SETTLED", CYCLE, true, new Waiting(55, Rule.MESSAGE_ID));

        assertThat(match(List.of(), payment)).singleElement().satisfies(finding -> {
            assertThat(finding.result()).isEqualTo(Result.MATCHED);
            assertThat(finding.lineId()).isEqualTo(55);
        });
    }

    /**
     * Starts from a statement that agrees, damages it at random while noting what should be found,
     * and shuffles it. The matcher has to find exactly the damage, whatever the order (V3).
     */
    @RepeatedTest(20)
    void findsExactlyTheDamageThatWasDone() {
        long seed = Long.getLong("settle.seed", System.nanoTime());
        Random random = new Random(seed);
        List<Known> payments = new ArrayList<>();
        List<Line> lines = new ArrayList<>();
        Map<Long, Result> expectedLines = new HashMap<>();
        List<UUID> expectedMissing = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            Known payment = settled(1 + random.nextInt(50)); // equal amounts are common, and must not confuse it
            payments.add(payment);
            Line line = lineFor(payment);
            switch (random.nextInt(8)) {
                case 0 -> expectedMissing.add(payment.paymentId());
                case 1 -> add(lines, expectedLines, new Line(line.id(), line.messageId(), line.endToEndId(),
                        line.minorUnits() + 1, line.account()), Result.AMOUNT_MISMATCH);
                case 2 -> add(lines, expectedLines, new Line(line.id(), line.messageId(), line.endToEndId(),
                        line.minorUnits(), "B-9"), Result.WRONG_ACCOUNT);
                case 3 -> {
                    add(lines, expectedLines, line, Result.MATCHED);
                    // Damaged as well, so that it is certain which of the two is the extra one.
                    add(lines, expectedLines, new Line(nextLine++, line.messageId(), line.endToEndId(),
                            line.minorUnits() + 5, line.account()), Result.DUPLICATE_LINE);
                }
                case 4 -> {
                    add(lines, expectedLines, line, Result.MATCHED);
                    add(lines, expectedLines, new Line(nextLine++, UUID.randomUUID().toString(), null,
                            line.minorUnits(), line.account()), Result.UNKNOWN_PAYMENT);
                }
                default -> add(lines, expectedLines, line, Result.MATCHED);
            }
        }
        Collections.shuffle(lines, random);
        Collections.shuffle(payments, random);

        List<Finding> findings = StatementMatcher.match(CYCLE, lines, payments, List.of());

        Map<Long, Result> byLine = new HashMap<>();
        List<UUID> missing = new ArrayList<>();
        for (Finding finding : findings) {
            if (finding.lineId() == null) {
                assertThat(finding.result()).isEqualTo(Result.MISSING_FROM_STATEMENT);
                missing.add(finding.paymentId());
            } else {
                assertThat(byLine.put(finding.lineId(), finding.result())).as("one finding per line, seed %d", seed).isNull();
            }
        }
        assertThat(byLine).as("seed %d", seed).isEqualTo(expectedLines);
        assertThat(missing).as("seed %d", seed).containsExactlyInAnyOrderElementsOf(expectedMissing);
    }

    private static void add(List<Line> lines, Map<Long, Result> expected, Line line, Result result) {
        lines.add(line);
        expected.put(line.id(), result);
    }

    private static List<Finding> match(List<Line> lines, Known... payments) {
        return StatementMatcher.match(CYCLE, lines, List.of(payments), List.of());
    }

    private static List<Result> results(List<Finding> findings) {
        return findings.stream().map(Finding::result).toList();
    }

    private static Known settled(long amount) {
        return known(amount, "SETTLED", CYCLE, false, null);
    }

    private static Known known(long amount, String state, Long cycle, boolean listedBefore, Waiting waiting) {
        return new Known(UUID.randomUUID(), UUID.randomUUID().toString(), amount, "B-1", state, cycle, listedBefore, waiting);
    }

    private Line lineFor(Known payment) {
        return new Line(nextLine++, payment.messageId(), payment.paymentId().toString(), payment.minorUnits(), payment.account());
    }
}
