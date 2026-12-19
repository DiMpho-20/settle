package dev.settle.messages;

import java.time.Instant;
import java.util.Objects;

/** The receiving bank's answer to an instruction (inspired by pacs.002). */
public record PaymentStatusReport(
        String messageId,
        Instant creationDateTime,
        String originalMessageId,
        String originalEndToEndId,
        TransactionStatus transactionStatus,
        String statusReason,
        String additionalInformation) {

    public PaymentStatusReport {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(originalMessageId, "originalMessageId");
        Objects.requireNonNull(originalEndToEndId, "originalEndToEndId");
        Objects.requireNonNull(transactionStatus, "transactionStatus");
        if (transactionStatus == TransactionStatus.RJCT && statusReason == null) {
            throw new IllegalArgumentException("A rejection needs a status reason");
        }
    }
}
