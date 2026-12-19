package dev.settle.core.payments;

/** The request cannot become a payment at all (no payment is stored). */
public class PaymentValidationException extends RuntimeException {

    public PaymentValidationException(String message) {
        super(message);
    }
}
