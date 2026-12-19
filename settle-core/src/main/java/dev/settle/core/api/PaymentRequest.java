package dev.settle.core.api;

/**
 * JSON body of {@code POST /payments}. Give either {@code payeeAccountId} (a Settle account) or
 * {@code beneficiary} (an account at another bank). The amount is a decimal string in major units.
 */
public record PaymentRequest(
        Long payerAccountId,
        Long payeeAccountId,
        BeneficiaryRequest beneficiary,
        String amount,
        String currency,
        String reference) {

    public record BeneficiaryRequest(String bankCode, String accountNumber, String name) {}
}
