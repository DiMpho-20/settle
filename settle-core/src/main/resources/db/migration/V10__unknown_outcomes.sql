-- Payments whose outcome is not known yet: when to check on them next, and the evidence that
-- resolves them. See docs/design/failure-handling.md.

-- The receiving bank must reject an instruction that first arrives at or after this instant.
-- NULL for instructions sent before expiry existed: for those, "never received" proves nothing.
ALTER TABLE payment_instruction ADD COLUMN expires_at timestamptz;

-- Status enquiries are attempts too, recorded next to the deliveries they follow up.
ALTER TABLE payment_attempt
    ADD COLUMN kind text NOT NULL DEFAULT 'INSTRUCTION' CHECK (kind IN ('INSTRUCTION', 'ENQUIRY')),
    DROP CONSTRAINT payment_attempt_outcome_check,
    ADD CONSTRAINT payment_attempt_outcome_check CHECK (
        outcome IN ('HTTP_ERROR', 'TIMEOUT', 'CONNECTION_ERROR')
        OR (kind = 'INSTRUCTION' AND outcome = 'DELIVERED')
        OR (kind = 'ENQUIRY' AND outcome IN ('ANSWERED', 'NOT_RECEIVED', 'INVALID_ANSWER')));

-- The status a report carried, so that evidence can be checked without parsing payloads. NULL for
-- reports received before this migration. CONFLICT: a report that contradicts a final outcome.
ALTER TABLE inbound_message
    ADD COLUMN reported_status text CHECK (reported_status IN ('ACSC', 'PDNG', 'RJCT')),
    DROP CONSTRAINT inbound_message_outcome_check,
    ADD CONSTRAINT inbound_message_outcome_check
        CHECK (outcome IN ('APPLIED', 'IGNORED', 'UNMATCHED', 'CONFLICT'));

CREATE INDEX inbound_message_conflict_idx ON inbound_message (received_at) WHERE outcome = 'CONFLICT';

-- When the resolver should next look at a payment. Every payment waiting on another bank has one,
-- so none can be forgotten; every other payment has none.
ALTER TABLE payment
    ADD COLUMN next_check_at  timestamptz,
    ADD COLUMN enquiry_count  integer NOT NULL DEFAULT 0 CHECK (enquiry_count >= 0);

UPDATE payment SET next_check_at = now() WHERE state IN ('ACCEPTED', 'ROUTED', 'UNKNOWN');

ALTER TABLE payment ADD CONSTRAINT payment_in_flight_has_next_check
    CHECK ((state IN ('ACCEPTED', 'ROUTED', 'UNKNOWN')) = (next_check_at IS NOT NULL));

CREATE INDEX payment_next_check_idx ON payment (next_check_at) WHERE next_check_at IS NOT NULL;
