package dev.settle.core.reconciliation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Compares the lines of one bank's statement with what Settle knows. It looks at nothing but its
 * arguments, so the same input always gives the same findings.
 *
 * <p>Every line gets exactly one finding, and every payment of the cycle is covered by a line or
 * gets a finding of its own (invariant V3). Amounts must be equal to the cent.
 */
final class StatementMatcher {

    enum Result {
        MATCHED,
        /** The bank booked something Settle never instructed, or never received. */
        UNKNOWN_PAYMENT,
        /** The bank booked a payment again that another line already accounts for. */
        DUPLICATE_LINE,
        AMOUNT_MISMATCH,
        WRONG_ACCOUNT,
        /** The bank paid, but Settle gave the money back to the payer. */
        REFUNDED_HERE,
        /** The bank took the money from its customer, but Settle turned the payment away. */
        REJECTED_HERE,
        /** The bank paid, but Settle does not know the outcome yet. */
        NOT_CLEARED_HERE,
        /** Settle cleared the payment, or credited an incoming one, but the bank does not list it. */
        MISSING_FROM_STATEMENT
    }

    /** How a line was tied to a payment, strongest first. */
    enum Rule { MESSAGE_ID, END_TO_END_ID }

    /**
     * A line of the statement; the ids are whatever the bank wrote.
     *
     * @param incoming whether the bank debited its customer, for a payment to Settle
     */
    record Line(long id, String messageId, String endToEndId, long minorUnits, String account, boolean incoming) {

        /** For a payment that Settle sent. */
        Line(long id, String messageId, String endToEndId, long minorUnits, String account) {
            this(id, messageId, endToEndId, minorUnits, account, false);
        }
    }

    /**
     * A payment to this bank or, if {@code incoming}, from it.
     *
     * @param messageId null if no instruction was ever sent
     * @param endToEndId the reference both sides know it by
     * @param cycleId the settlement cycle it cleared or was credited in; null if neither happened
     * @param listedBefore whether an earlier statement already had a line for it
     * @param waiting the line of an earlier statement that came before Settle knew the outcome and is
     *     still unmatched; null if there is none
     */
    record Known(UUID paymentId, String messageId, long minorUnits, String account, String state, Long cycleId,
                 boolean listedBefore, Waiting waiting, String endToEndId, boolean incoming) {

        /** For a payment that Settle sent, whose reference is its id. */
        Known(UUID paymentId, String messageId, long minorUnits, String account, String state, Long cycleId,
              boolean listedBefore, Waiting waiting) {
            this(paymentId, messageId, minorUnits, account, state, cycleId, listedBefore, waiting, paymentId.toString(), false);
        }

        private boolean agreesWith(Line line) {
            return minorUnits == line.minorUnits() && account.equals(line.account());
        }
    }

    record Waiting(long lineId, Rule rule) {}

    /** {@code lineId} is null for a missing payment, {@code paymentId} for an unknown one. */
    record Finding(Result result, Long lineId, UUID paymentId, Rule rule, String reason, boolean incoming) {

        Finding(Result result, Long lineId, UUID paymentId, Rule rule, String reason) {
            this(result, lineId, paymentId, rule, reason, false);
        }
    }

    private record Tie(Line line, Known payment, Rule rule) {}

    private StatementMatcher() {}

    /**
     * @param cycleId the settled cycle the statement is for
     * @param payments every payment in the cycle, and any other payment a line could refer to
     * @param refusedBefore earlier cycles whose statement was refused; a missing line may be on one of them
     */
    static List<Finding> match(long cycleId, List<Line> lines, Collection<Known> payments, List<Long> refusedBefore) {
        String missing = " in this cycle, but on no statement from the bank" + (refusedBefore.isEmpty() ? ""
                : "; its line may be on the statement for settlement cycle " + refusedBefore.getLast() + ", which is not usable yet");
        Map<String, Known> byMessageId = new HashMap<>();
        Map<String, Known> byEndToEndId = new HashMap<>();
        Set<UUID> listed = new HashSet<>();
        for (Known payment : payments) {
            if (payment.messageId() != null) {
                byMessageId.put(key(payment.incoming(), payment.messageId()), payment);
            }
            byEndToEndId.put(key(payment.incoming(), payment.endToEndId()), payment);
            if (payment.listedBefore()) {
                listed.add(payment.paymentId());
            }
        }

        List<Finding> findings = new ArrayList<>();
        List<Tie> agreeing = new ArrayList<>();
        List<Tie> differing = new ArrayList<>();
        for (Line line : lines) {
            Tie tie = tie(line, byMessageId, byEndToEndId);
            if (tie == null) {
                findings.add(new Finding(Result.UNKNOWN_PAYMENT, line.id(), null, null, "no payment " + (line.incoming() ? "from" : "to")
                        + " this bank has instruction " + line.messageId() + " or reference " + line.endToEndId(), line.incoming()));
            } else {
                (tie.payment().agreesWith(line) ? agreeing : differing).add(tie);
            }
        }
        // If a payment is listed twice, the line that agrees with it is the real one, in whatever order they come.
        agreeing.forEach(tie -> findings.add(judge(cycleId, tie, listed)));
        differing.forEach(tie -> findings.add(judge(cycleId, tie, listed)));

        for (Known payment : payments) {
            if (payment.cycleId() == null || payment.cycleId() != cycleId) {
                continue;
            }
            if (payment.waiting() != null) {
                findings.add(new Finding(Result.MATCHED, payment.waiting().lineId(), payment.paymentId(), payment.waiting().rule(),
                        "listed on an earlier statement, before Settle knew the outcome"));
            } else if (!listed.contains(payment.paymentId())) {
                findings.add(new Finding(Result.MISSING_FROM_STATEMENT, null, payment.paymentId(), null,
                        (payment.incoming() ? "credited" : "cleared") + missing, payment.incoming()));
            }
        }
        return findings;
    }

    /** The two directions have their ids from different banks, so equal ones mean nothing. */
    private static String key(boolean incoming, String id) {
        return (incoming ? "from the bank " : "to the bank ") + id;
    }

    private static Tie tie(Line line, Map<String, Known> byMessageId, Map<String, Known> byEndToEndId) {
        Known payment = byMessageId.get(key(line.incoming(), line.messageId()));
        if (payment != null) {
            return new Tie(line, payment, Rule.MESSAGE_ID);
        }
        payment = byEndToEndId.get(key(line.incoming(), line.endToEndId()));
        return payment == null ? null : new Tie(line, payment, Rule.END_TO_END_ID);
    }

    private static Finding judge(long cycleId, Tie tie, Set<UUID> listed) {
        Known payment = tie.payment();
        Line line = tie.line();
        if (!listed.add(payment.paymentId())) {
            return finding(Result.DUPLICATE_LINE, tie, "another line already accounts for this payment");
        }
        if (payment.minorUnits() != line.minorUnits()) {
            return finding(Result.AMOUNT_MISMATCH, tie,
                    "the bank booked " + line.minorUnits() + " minor units, the payment is " + payment.minorUnits());
        }
        if (!payment.account().equals(line.account())) {
            return finding(Result.WRONG_ACCOUNT, tie, payment.incoming()
                    ? "the bank booked a payment to " + line.account() + ", it was to " + payment.account()
                    : "the bank credited " + line.account() + ", the payment is to " + payment.account());
        }
        if (payment.state().equals("REVERSED")) {
            return finding(Result.REFUNDED_HERE, tie, "the bank paid, but the payer has been refunded");
        }
        if (payment.state().equals("REJECTED")) {
            return finding(Result.REJECTED_HERE, tie, "the bank debited its customer, but Settle rejected the payment");
        }
        if (payment.cycleId() == null) {
            return finding(Result.NOT_CLEARED_HERE, tie, "the bank paid, but the payment is still " + payment.state());
        }
        return finding(Result.MATCHED, tie, payment.cycleId() == cycleId ? "same amount and account"
                : "same amount and account; " + (payment.incoming() ? "credited" : "cleared") + " in settlement cycle " + payment.cycleId());
    }

    private static Finding finding(Result result, Tie tie, String reason) {
        return new Finding(result, tie.line().id(), tie.payment().paymentId(), tie.rule(), reason, tie.payment().incoming());
    }
}
