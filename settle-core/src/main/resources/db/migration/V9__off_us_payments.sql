-- Off-us payments through the switch. See docs/design/off-us-payments.md.

-- Participant banks reachable through the switch (the routing table). Synced from configuration.
CREATE TABLE participant (
    code       text        PRIMARY KEY CHECK (code ~ '^[A-Z0-9]{3,11}$'),
    name       text        NOT NULL,
    base_url   text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- A payment has either a local payee account (on-us) or an external beneficiary (off-us).
ALTER TABLE payment
    ALTER COLUMN payee_account_id DROP NOT NULL,
    ADD COLUMN creditor_agent   text REFERENCES participant (code),
    ADD COLUMN creditor_account text CHECK (length(creditor_account) BETWEEN 1 AND 34),
    ADD COLUMN creditor_name    text CHECK (length(creditor_name) <= 140),
    ADD CONSTRAINT payment_external_beneficiary_complete
        CHECK ((creditor_agent IS NULL) = (creditor_account IS NULL)),
    ADD CONSTRAINT payment_exactly_one_beneficiary
        CHECK ((payee_account_id IS NULL) <> (creditor_agent IS NULL));

-- One instruction per off-us payment for now; its message id is what the receiver deduplicates on.
CREATE TABLE payment_instruction (
    message_id       uuid        PRIMARY KEY,
    payment_id       uuid        NOT NULL UNIQUE REFERENCES payment (id),
    participant_code text        NOT NULL REFERENCES participant (code),
    payload          text        NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now()
);

-- Every delivery attempt, successful or not.
CREATE TABLE payment_attempt (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    message_id   uuid        NOT NULL REFERENCES payment_instruction (message_id),
    attempted_at timestamptz NOT NULL DEFAULT now(),
    outcome      text        NOT NULL CHECK (outcome IN ('DELIVERED', 'HTTP_ERROR', 'TIMEOUT', 'CONNECTION_ERROR')),
    http_status  integer,
    duration_ms  integer     NOT NULL CHECK (duration_ms >= 0),
    detail       text
);

CREATE INDEX payment_attempt_message_idx ON payment_attempt (message_id, id);

-- Every message received from a participant, recorded by its id before it is applied (M2).
CREATE TABLE inbound_message (
    message_id       text        PRIMARY KEY,
    participant_code text        NOT NULL REFERENCES participant (code),
    message_type     text        NOT NULL,
    payload          text        NOT NULL,
    payment_id       uuid        REFERENCES payment (id),
    outcome          text        NOT NULL CHECK (outcome IN ('APPLIED', 'IGNORED', 'UNMATCHED')),
    detail           text,
    received_at      timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX inbound_message_payment_idx ON inbound_message (payment_id);

-- Explicit, auditable reversals: the original entry is never modified.
CREATE TABLE reversal (
    id                 bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id         uuid        NOT NULL UNIQUE REFERENCES payment (id),
    original_entry_id  bigint      NOT NULL REFERENCES journal_entry (id),
    reversing_entry_id bigint      NOT NULL UNIQUE REFERENCES journal_entry (id),
    reason             text        NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now()
);

CREATE TRIGGER payment_instruction_append_only BEFORE UPDATE OR DELETE ON payment_instruction
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER payment_attempt_append_only BEFORE UPDATE OR DELETE ON payment_attempt
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER inbound_message_append_only BEFORE UPDATE OR DELETE ON inbound_message
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER reversal_append_only BEFORE UPDATE OR DELETE ON reversal
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();

GRANT SELECT, INSERT, UPDATE ON participant         TO settle_app;
GRANT SELECT, INSERT         ON payment_instruction TO settle_app;
GRANT SELECT, INSERT         ON payment_attempt     TO settle_app;
GRANT SELECT, INSERT         ON inbound_message     TO settle_app;
GRANT SELECT, INSERT         ON reversal            TO settle_app;
