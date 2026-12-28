package dev.settle.core.paymentswitch;

import dev.settle.messages.PaymentStatusReport;
import java.util.UUID;

/**
 * What came back when a participant was asked about an instruction. {@code report} and
 * {@code payload} (its raw body) are set only for ANSWERED.
 */
public record EnquiryResult(UUID messageId, Outcome outcome, Integer httpStatus, long durationMs, String detail,
                            PaymentStatusReport report, String payload) {

    public enum Outcome {
        /** The participant reported a status for this instruction. */
        ANSWERED,
        /** The participant states that this instruction never reached it. */
        NOT_RECEIVED,
        /** Something answered, but not with a usable statement about this instruction. */
        INVALID_ANSWER,
        HTTP_ERROR, TIMEOUT, CONNECTION_ERROR,
        /** The answer was larger than Settle reads. */
        TOO_LARGE
    }
}
