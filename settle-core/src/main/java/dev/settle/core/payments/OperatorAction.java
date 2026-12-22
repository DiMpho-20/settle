package dev.settle.core.payments;

import java.time.Instant;
import java.util.UUID;

/** Something a person did by hand. {@code messageId} is set only for REVIEW_CONFLICT. */
public record OperatorAction(Type action, UUID paymentId, String messageId, String operator, String reason,
                             Instant performedAt) {

    public enum Type { RETRY_DELIVERY, CLEAR, REVERSE, REVIEW_CONFLICT }

    /** Who is acting and why; both are required. */
    public record Justification(String operator, String reason) {

        public Justification {
            if (operator == null || operator.isBlank() || operator.length() > 100) {
                throw new PaymentValidationException("operator is required, at most 100 characters");
            }
            if (reason == null || reason.isBlank() || reason.length() > 500) {
                throw new PaymentValidationException("reason is required, at most 500 characters");
            }
        }
    }
}
