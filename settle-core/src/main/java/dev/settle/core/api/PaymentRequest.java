package dev.settle.core.api;

/** JSON body of {@code POST /payments}. The amount is a decimal string in major units. */
public record PaymentRequest(Long payerAccountId, Long payeeAccountId, String amount, String currency, String reference) {}
