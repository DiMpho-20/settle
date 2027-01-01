package dev.settle.core.customers;

/** Something in the sign-up form cannot be used. The message is written for the person who filled it in. */
public class InvalidSignUpException extends RuntimeException {

    private final String field;

    InvalidSignUpException(String field, String message) {
        super(message);
        this.field = field;
    }

    public String field() {
        return field;
    }
}
