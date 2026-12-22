package dev.settle.core.payments;

/** The requested manual action would be unsafe or has no effect in the current state. */
public class RepairNotAllowedException extends RuntimeException {

    public RepairNotAllowedException(String message) {
        super(message);
    }
}
