-- Settlement cycles, net positions, bank statements and their reconciliation.
-- See docs/design/settlement.md and ADR-0011.

-- One period between two cut-offs, per currency. Cycles of a currency follow each other without
-- gaps: each opens exactly when the previous one closes.
CREATE TABLE settlement_cycle (
    id               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    currency         char(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    business_date    date        NOT NULL,
    opens_at         timestamptz NOT NULL,  -- inclusive
    closes_at        timestamptz NOT NULL,  -- exclusive: the cut-off itself belongs to the next cycle
    status           text        NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'SETTLED')),
    -- NULL on a settled cycle in which no payment cleared.
    journal_entry_id bigint      UNIQUE REFERENCES journal_entry (id),
    settled_at       timestamptz,
    CONSTRAINT settlement_cycle_has_duration CHECK (opens_at < closes_at),
    CONSTRAINT settlement_cycle_settled_has_time CHECK ((status = 'SETTLED') = (settled_at IS NOT NULL)),
    CONSTRAINT settlement_cycle_entry_only_when_settled CHECK (status = 'SETTLED' OR journal_entry_id IS NULL),
    UNIQUE (currency, opens_at),
    UNIQUE (currency, closes_at)
);

CREATE INDEX settlement_cycle_open_idx ON settlement_cycle (closes_at) WHERE status = 'OPEN';

-- S2: at most one settlement entry per cycle, whatever the code does.
CREATE UNIQUE INDEX journal_entry_one_per_settlement_cycle
    ON journal_entry (reference)
    WHERE entry_type = 'SETTLEMENT';

CREATE FUNCTION protect_settlement_cycle() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.status = 'SETTLED'
       OR (OLD.currency, OLD.business_date, OLD.opens_at, OLD.closes_at)
          IS DISTINCT FROM (NEW.currency, NEW.business_date, NEW.opens_at, NEW.closes_at) THEN
        RAISE EXCEPTION 'settlement cycle % can only be settled once, and never moved or deleted', OLD.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER settlement_cycle_protected BEFORE UPDATE OR DELETE ON settlement_cycle
    FOR EACH ROW EXECUTE FUNCTION protect_settlement_cycle();

-- What each bank receives (positive) or pays (negative) for a cycle, the home institution included.
CREATE TABLE settlement_position (
    cycle_id      bigint  NOT NULL REFERENCES settlement_cycle (id),
    bank_code     text    NOT NULL,
    payment_count integer NOT NULL CHECK (payment_count > 0),
    net_amount    bigint  NOT NULL,
    PRIMARY KEY (cycle_id, bank_code)
);

-- S3: when a payment cleared, and the one cycle that puts it in.
ALTER TABLE payment
    ADD COLUMN cleared_at          timestamptz,
    ADD COLUMN settlement_cycle_id bigint REFERENCES settlement_cycle (id);

UPDATE payment p
   SET cleared_at = (SELECT max(t.occurred_at) FROM payment_transition t
                      WHERE t.payment_id = p.id AND t.to_state = 'CLEARED')
 WHERE p.state = 'CLEARED';

-- Payments that cleared before cycles existed form one catch-up cycle per currency, which closes
-- now. It opens a day early because the banks booked those payments before Settle cleared them.
INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at)
SELECT currency, now()::date, min(cleared_at) - interval '1 day', greatest(now(), max(cleared_at) + interval '1 millisecond')
  FROM payment WHERE state = 'CLEARED' GROUP BY currency;

UPDATE payment p SET settlement_cycle_id = c.id
  FROM settlement_cycle c
 WHERE p.state = 'CLEARED' AND c.currency = p.currency;

ALTER TABLE payment ADD CONSTRAINT payment_cleared_belongs_to_a_cycle CHECK (
    (state IN ('CLEARED', 'SETTLED')) = (cleared_at IS NOT NULL)
    AND (cleared_at IS NULL) = (settlement_cycle_id IS NULL));

CREATE INDEX payment_settlement_cycle_idx ON payment (settlement_cycle_id) WHERE settlement_cycle_id IS NOT NULL;

CREATE FUNCTION check_payment_cycle() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.settlement_cycle_id IS NOT NULL THEN
        IF (OLD.settlement_cycle_id, OLD.cleared_at) IS DISTINCT FROM (NEW.settlement_cycle_id, NEW.cleared_at) THEN
            RAISE EXCEPTION 'payment % already belongs to settlement cycle %', OLD.id, OLD.settlement_cycle_id
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;
    ELSIF NEW.settlement_cycle_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM settlement_cycle c
             WHERE c.id = NEW.settlement_cycle_id AND c.status = 'OPEN' AND c.currency = NEW.currency
               AND NEW.cleared_at >= c.opens_at AND NEW.cleared_at < c.closes_at) THEN
        RAISE EXCEPTION 'payment % cleared at % does not belong in settlement cycle %',
                NEW.id, NEW.cleared_at, NEW.settlement_cycle_id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payment_clears_into_its_cycle
    BEFORE INSERT OR UPDATE OF settlement_cycle_id, cleared_at ON payment
    FOR EACH ROW EXECUTE FUNCTION check_payment_cycle();

-- A bank's own account of what it booked during a cycle. One per bank and cycle: storing it and
-- reconciling it is one transaction, so a statement that is here has been reconciled.
CREATE TABLE participant_statement (
    id               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    statement_id     text        NOT NULL,
    participant_code text        NOT NULL REFERENCES participant (code),
    cycle_id         bigint      NOT NULL REFERENCES settlement_cycle (id),
    entry_count      integer     NOT NULL CHECK (entry_count >= 0),
    total_amount     bigint      NOT NULL CHECK (total_amount >= 0),
    payload          text        NOT NULL,
    received_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (cycle_id, participant_code),
    UNIQUE (participant_code, statement_id)
);

CREATE TABLE statement_line (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    statement_id        bigint      NOT NULL REFERENCES participant_statement (id),
    line_number         integer     NOT NULL CHECK (line_number > 0),
    entry_reference     text        NOT NULL,
    original_message_id text,
    end_to_end_id       text,
    amount              bigint      NOT NULL CHECK (amount > 0),
    creditor_account    text,
    booked_at           timestamptz NOT NULL,
    UNIQUE (statement_id, line_number)
);

-- What reconciliation concluded about a statement line, a payment, or the two together.
CREATE TABLE reconciliation_item (
    id                bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    statement_id      bigint      NOT NULL REFERENCES participant_statement (id),
    statement_line_id bigint      REFERENCES statement_line (id),
    payment_id        uuid        REFERENCES payment (id),
    result            text        NOT NULL CHECK (result IN (
                          'MATCHED', 'UNKNOWN_PAYMENT', 'DUPLICATE_LINE', 'AMOUNT_MISMATCH', 'WRONG_ACCOUNT',
                          'REFUNDED_HERE', 'NOT_CLEARED_HERE', 'MISSING_FROM_STATEMENT')),
    -- How the line was tied to the payment.
    rule              text        CHECK (rule IN ('MESSAGE_ID', 'END_TO_END_ID')),
    reason            text        NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT reconciliation_item_names_its_subject CHECK (
        (statement_line_id IS NULL) = (result = 'MISSING_FROM_STATEMENT')
        AND (payment_id IS NULL) = (result = 'UNKNOWN_PAYMENT')
        AND (rule IS NULL) = (statement_line_id IS NULL OR payment_id IS NULL)),
    UNIQUE (statement_id, statement_line_id)
);

-- A line and a payment can each be matched only once, across all statements.
CREATE UNIQUE INDEX reconciliation_item_line_matched_once    ON reconciliation_item (statement_line_id) WHERE result = 'MATCHED';
CREATE UNIQUE INDEX reconciliation_item_payment_matched_once ON reconciliation_item (payment_id)        WHERE result = 'MATCHED';
CREATE INDEX reconciliation_item_payment_idx   ON reconciliation_item (payment_id);
CREATE INDEX reconciliation_item_exception_idx ON reconciliation_item (id) WHERE result <> 'MATCHED';

-- How an exception was closed: by a person with a reason, or by a later match (a payment and its
-- line that fell on different sides of a cut-off). It never changes the ledger.
CREATE TABLE reconciliation_resolution (
    item_id         bigint      PRIMARY KEY REFERENCES reconciliation_item (id),
    matched_item_id bigint      REFERENCES reconciliation_item (id),
    operator        text        CHECK (length(trim(operator)) BETWEEN 1 AND 100),
    reason          text        NOT NULL CHECK (length(trim(reason)) BETWEEN 1 AND 500),
    resolved_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT reconciliation_resolution_by_match_or_person CHECK ((matched_item_id IS NULL) <> (operator IS NULL))
);

CREATE TRIGGER settlement_position_append_only BEFORE UPDATE OR DELETE ON settlement_position
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER participant_statement_append_only BEFORE UPDATE OR DELETE ON participant_statement
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER statement_line_append_only BEFORE UPDATE OR DELETE ON statement_line
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER reconciliation_item_append_only BEFORE UPDATE OR DELETE ON reconciliation_item
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER reconciliation_resolution_append_only BEFORE UPDATE OR DELETE ON reconciliation_resolution
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();

GRANT SELECT, INSERT, UPDATE ON settlement_cycle          TO settle_app;
GRANT SELECT, INSERT         ON settlement_position       TO settle_app;
GRANT SELECT, INSERT         ON participant_statement     TO settle_app;
GRANT SELECT, INSERT         ON statement_line            TO settle_app;
GRANT SELECT, INSERT         ON reconciliation_item       TO settle_app;
GRANT SELECT, INSERT         ON reconciliation_resolution TO settle_app;
