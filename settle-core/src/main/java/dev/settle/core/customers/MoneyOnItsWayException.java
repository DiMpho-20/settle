package dev.settle.core.customers;

/** The account cannot be closed yet: a payment to another bank could still come back to it. */
public class MoneyOnItsWayException extends RuntimeException {

    MoneyOnItsWayException() {
        super("a payment is still on its way; try again when it has arrived or come back");
    }
}
