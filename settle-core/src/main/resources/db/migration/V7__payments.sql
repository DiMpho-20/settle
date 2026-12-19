-- Payment lifecycle, kept separate from the ledger. A payment references the journal entries it
-- causes; many lifecycle states move no money at all. See docs/DOMAIN_MODEL.md.

CREATE TABLE payment (
    id               uuid        PRIMARY KEY,
    state            text        NOT NULL CHECK (state IN (
                         'RECEIVED', 'REJECTED', 'COMPLETED',
                         'ACCEPTED', 'ROUTED', 'UNKNOWN', 'CLEARED', 'REVERSED', 'SETTLED')),
    payer_account_id bigint      NOT NULL REFERENCES account (id),
    payee_account_id bigint      NOT NULL REFERENCES account (id),
    amount           bigint      NOT NULL CHECK (amount > 0),
    currency         char(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    reference        text        CHECK (length(reference) <= 140),
    rejection_reason text,
    journal_entry_id bigint      UNIQUE REFERENCES journal_entry (id),
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT payment_distinct_accounts CHECK (payer_account_id <> payee_account_id),
    CONSTRAINT payment_completed_has_entry CHECK (state <> 'COMPLETED' OR journal_entry_id IS NOT NULL),
    CONSTRAINT payment_rejected_has_no_entry CHECK (state <> 'REJECTED' OR journal_entry_id IS NULL)
);

CREATE INDEX payment_payer_idx ON payment (payer_account_id, created_at);

-- Audit trail of every state change. Append only, like the ledger.
CREATE TABLE payment_transition (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id  uuid        NOT NULL REFERENCES payment (id),
    from_state  text,
    to_state    text        NOT NULL,
    cause       text        NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX payment_transition_payment_idx ON payment_transition (payment_id, id);

CREATE TRIGGER payment_transition_append_only
    BEFORE UPDATE OR DELETE ON payment_transition
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();

-- P1: at most one journal entry of each type per payment, whatever the code does.
CREATE UNIQUE INDEX journal_entry_one_per_payment_and_type
    ON journal_entry (entry_type, reference)
    WHERE reference LIKE 'payment:%';

GRANT SELECT, INSERT, UPDATE ON payment            TO settle_app;
GRANT SELECT, INSERT         ON payment_transition TO settle_app;
