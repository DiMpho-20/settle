package dev.settle.messages;

import java.util.Objects;

/**
 * The receiving bank's answer to a status enquiry about an instruction it has never seen, sent as
 * the body of a 404. Naming the message id separates "this bank did not receive that instruction"
 * from any other 404, such as one caused by a wrong URL.
 */
public record InstructionNotReceived(String originalMessageId) {

    public InstructionNotReceived {
        Objects.requireNonNull(originalMessageId, "originalMessageId");
    }
}
