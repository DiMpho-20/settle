-- An answer larger than Settle reads is an outcome of its own (ADR-0013). Like a timeout, it says
-- nothing about the payment.
ALTER TABLE payment_attempt
    DROP CONSTRAINT payment_attempt_outcome_check,
    ADD CONSTRAINT payment_attempt_outcome_check CHECK (
        outcome IN ('HTTP_ERROR', 'TIMEOUT', 'CONNECTION_ERROR', 'TOO_LARGE')
        OR (kind = 'INSTRUCTION' AND outcome = 'DELIVERED')
        OR (kind = 'ENQUIRY' AND outcome IN ('ANSWERED', 'NOT_RECEIVED', 'INVALID_ANSWER')));
