package dev.settle.core.payments;

import dev.settle.core.paymentswitch.DeliveryResult;
import dev.settle.core.paymentswitch.EnquiryResult;
import java.time.Duration;
import java.time.Instant;

/**
 * A payment that has been waiting on another bank for too long. {@code expiresAt} is when the bank
 * must stop accepting its instruction, null if it has none or it never expires. {@code received} is
 * whether that bank ever showed it has the instruction; {@code delivery} and {@code lastEnquiry}
 * are null if none was attempted.
 */
public record UnresolvedPayment(Payment payment, Duration age, Instant nextCheckAt, Instant expiresAt, boolean received,
                                DeliveryResult.Outcome delivery, EnquiryResult.Outcome lastEnquiry) {

    /** Why the payment is still open, in words an operator can act on. */
    public String explanation() {
        if (delivery == null && payment.state() == PaymentState.ACCEPTED) {
            return "not sent yet; if it stays here, look for its dead letter";
        }
        if (lastEnquiry == null) {
            return "waiting for the beneficiary bank";
        }
        return switch (lastEnquiry) {
            case ANSWERED -> "the beneficiary bank has it but has not decided";
            case NOT_RECEIVED -> received
                    ? "the beneficiary bank had it but now says it never received it; needs a person"
                    : "not received so far; reversed once the instruction can no longer arrive";
            case INVALID_ANSWER, HTTP_ERROR, TIMEOUT, CONNECTION_ERROR, TOO_LARGE ->
                    "the beneficiary bank does not answer enquiries";
        };
    }
}
