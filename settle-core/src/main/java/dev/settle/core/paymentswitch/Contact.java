package dev.settle.core.paymentswitch;

import java.time.Instant;

/**
 * What has passed between Settle and the bank about one payment.
 *
 * @param expiresAt when the bank must stop accepting the instruction; null if there is no instruction, or it never has to
 * @param received whether the bank ever showed that it has the instruction: by acknowledging it or reporting on it
 * @param delivery DELIVERED if any attempt was, otherwise the outcome of the latest one; null if none was made
 * @param lastEnquiry how the latest enquiry ended; null if none was made
 */
public record Contact(Instant expiresAt, boolean received, DeliveryResult.Outcome delivery, EnquiryResult.Outcome lastEnquiry) {}
