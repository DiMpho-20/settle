package dev.settle.core.incoming;

/** The bank used a message id again for something else. The first message keeps its outcome. */
public class MessageIdReusedException extends RuntimeException {

    MessageIdReusedException(String messageId) {
        super("message id " + messageId + " belongs to an earlier instruction with other content");
    }
}
