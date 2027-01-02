package dev.settle.simulator;

import java.time.Duration;

/**
 * How the bank misbehaves, set through {@code PUT /admin/behaviour} and applied to every
 * instruction received until it is changed. The settings are deliberate rather than random, so a
 * test or demo reproduces exactly the failure it names. Omitted fields mean well-behaved.
 *
 * @param instructionFault what goes wrong while receiving the instruction
 * @param holdMillis how long the caller waits for an answer (LOSE, WITHHOLD_ACK) or for the
 *     rest of one (STALL_ANSWER), or how long the
 *     instruction spends in transit (ARRIVE_LATE)
 * @param processingMillis how long the bank takes to decide; meanwhile it reports PDNG
 * @param rejectReason reject every payment with this status reason
 * @param reportCopies how many times each final report is delivered, under one message id; 0 means
 *     the report is never sent and only an enquiry reveals the outcome
 * @param reorderReports deliver the interim PDNG report after the final one
 * @param contradictReport follow the final report with one claiming the opposite outcome
 * @param enquiriesUnavailable answer status enquiries with 503
 * @param statementFault what is wrong with the statements the bank sends; its books stay right
 * @param recoverAfterMillis after this time the bank behaves as it usually does; null for never
 */
public record Behaviour(
        InstructionFault instructionFault,
        Long holdMillis,
        Long processingMillis,
        String rejectReason,
        Integer reportCopies,
        Boolean reorderReports,
        Boolean contradictReport,
        Boolean enquiriesUnavailable,
        StatementFault statementFault,
        Long recoverAfterMillis) {

    public enum InstructionFault {
        NONE,
        /** The bank is out of order: it answers with an error and takes nothing in. */
        UNAVAILABLE,
        /** The instruction never reaches the bank and the caller gets no answer in time. */
        LOSE,
        /** The bank processes the instruction, but its acknowledgement does not arrive in time. */
        WITHHOLD_ACK,
        /** The bank processes the instruction, sends the status and half of its acknowledgement, then goes silent. */
        STALL_ANSWER,
        /** The instruction is still in transit when the caller gives up, and arrives afterwards. */
        ARRIVE_LATE,
        /** The bank dies before recording the instruction. */
        CRASH_BEFORE_PROCESSING,
        /** The bank dies after crediting the beneficiary, before acknowledging or reporting. */
        CRASH_AFTER_PROCESSING
    }

    /** Each fault but the last changes one line, the first, and keeps the statement's totals consistent. */
    public enum StatementFault {
        NONE,
        /** A booked credit is left out. */
        OMIT_LINE,
        /** A credit is listed twice. */
        REPEAT_LINE,
        /** A credit is listed with one cent more. */
        WRONG_AMOUNT,
        /** A credit is listed for a different account. */
        WRONG_ACCOUNT,
        /** A credit is listed that nobody instructed. */
        INVENT_LINE,
        /** Statements cannot be fetched. */
        UNAVAILABLE
    }

    public static final Behaviour WELL_BEHAVED = new Behaviour(null, null, null, null, null, null, null, null, null, null);

    public Behaviour {
        instructionFault = instructionFault == null ? InstructionFault.NONE : instructionFault;
        holdMillis = holdMillis == null ? 5_000 : holdMillis;
        processingMillis = processingMillis == null ? 0 : processingMillis;
        reportCopies = reportCopies == null ? 1 : reportCopies;
        reorderReports = reorderReports != null && reorderReports;
        contradictReport = contradictReport != null && contradictReport;
        enquiriesUnavailable = enquiriesUnavailable != null && enquiriesUnavailable;
        statementFault = statementFault == null ? StatementFault.NONE : statementFault;
        if (holdMillis < 0 || processingMillis < 0 || reportCopies < 0 || (recoverAfterMillis != null && recoverAfterMillis < 0)) {
            throw new IllegalArgumentException("durations and counts cannot be negative");
        }
    }

    public Duration hold() {
        return Duration.ofMillis(holdMillis);
    }

    public Duration processing() {
        return Duration.ofMillis(processingMillis);
    }
}
