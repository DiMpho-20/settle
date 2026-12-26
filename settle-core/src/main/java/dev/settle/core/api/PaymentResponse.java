package dev.settle.core.api;

import dev.settle.core.payments.Payment;
import java.time.Instant;
import java.util.UUID;

public record PaymentResponse(
        UUID id,
        String state,
        long payerAccountId,
        Long payeeAccountId,
        PaymentRequest.BeneficiaryRequest beneficiary,
        String amount,
        String currency,
        String reference,
        String rejectionReason,
        Instant createdAt,
        String correlationId) {

    static PaymentResponse from(Payment payment) {
        return new PaymentResponse(
                payment.id(),
                payment.state().name(),
                payment.payer().value(),
                payment.payee() == null ? null : payment.payee().value(),
                payment.beneficiary() == null ? null : new PaymentRequest.BeneficiaryRequest(
                        payment.beneficiary().bankCode(), payment.beneficiary().accountNumber(), payment.beneficiary().name()),
                payment.amount().toMajorUnits().toPlainString(),
                payment.amount().currency().getCurrencyCode(),
                payment.reference(),
                payment.rejectionReason(),
                payment.createdAt(),
                payment.correlationId());
    }
}
