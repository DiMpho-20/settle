package dev.settle.core.paymentswitch;

import java.util.UUID;

/** The outcome of one attempt to hand an instruction to a participant. */
public record DeliveryResult(UUID messageId, Outcome outcome, Integer httpStatus, long durationMs, String detail) {

    public enum Outcome { DELIVERED, HTTP_ERROR, TIMEOUT, CONNECTION_ERROR, TOO_LARGE }

    public boolean delivered() {
        return outcome == Outcome.DELIVERED;
    }
}
