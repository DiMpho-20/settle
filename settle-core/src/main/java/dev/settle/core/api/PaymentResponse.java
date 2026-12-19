package dev.settle.core.api;

import dev.settle.core.payments.Payment;
import java.time.Instant;
import java.util.UUID;

public record PaymentResponse(
        UUID id,
        String state,
        long payerAccountId,
        long payeeAccountId,
        String amount,
        String currency,
        String reference,
        String rejectionReason,
        Instant createdAt) {

    static PaymentResponse from(Payment payment) {
        return new PaymentResponse(
                payment.id(),
                payment.state().name(),
                payment.payer().value(),
                payment.payee().value(),
                payment.amount().toMajorUnits().toPlainString(),
                payment.amount().currency().getCurrencyCode(),
                payment.reference(),
                payment.rejectionReason(),
                payment.createdAt());
    }
}
