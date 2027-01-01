-- Payments that other banks send to Settle's customers. See docs/design/incoming-payments.md and ADR-0018.
--
-- An instruction is decided in the transaction that stores it, so a row always has its outcome. A bank's
-- message id is taken once, whatever the outcome was: the same message again gets the same answer.
CREATE TABLE incoming_payment (
    id                  uuid        PRIMARY KEY,
    participant_code    text        NOT NULL REFERENCES participant (code),
    message_id          text        NOT NULL CHECK (length(message_id) BETWEEN 1 AND 100),
    end_to_end_id       text        NOT NULL CHECK (length(end_to_end_id) BETWEEN 1 AND 100),
    state               text        NOT NULL CHECK (state IN ('CREDITED', 'REJECTED', 'SETTLED')),
    -- As the bank wrote it. account_id is the customer it belongs to, if there is one.
    creditor_account    text        NOT NULL CHECK (length(creditor_account) BETWEEN 1 AND 100),
    account_id          bigint      REFERENCES account (id),
    amount              bigint      NOT NULL CHECK (amount > 0),
    currency            char(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    debtor_name         text        CHECK (length(debtor_name) <= 140),
    debtor_account      text        CHECK (length(debtor_account) <= 100),
    reference           text        CHECK (length(reference) <= 140),
    expires_at          timestamptz,
    reason_code         text,
    reason              text        CHECK (length(reason) <= 500),
    -- The answer the bank gets, now and whenever it asks again.
    report_id           text        NOT NULL UNIQUE,
    decided_at          timestamptz NOT NULL,
    journal_entry_id    bigint      UNIQUE REFERENCES journal_entry (id),
    settlement_cycle_id bigint      REFERENCES settlement_cycle (id),
    payload             text        NOT NULL,
    correlation_id      text        CHECK (length(correlation_id) BETWEEN 1 AND 64),
    received_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT incoming_payment_credited_or_explained CHECK (
        CASE WHEN state = 'REJECTED'
             THEN reason_code IS NOT NULL AND journal_entry_id IS NULL AND settlement_cycle_id IS NULL
             ELSE reason_code IS NULL AND journal_entry_id IS NOT NULL AND settlement_cycle_id IS NOT NULL
                  AND account_id IS NOT NULL END),
    CONSTRAINT incoming_payment_message_once UNIQUE (participant_code, message_id)
);

-- I1: a bank's reference is credited once, also when it comes in a new message.
CREATE UNIQUE INDEX incoming_payment_reference_once ON incoming_payment (participant_code, end_to_end_id)
    WHERE state <> 'REJECTED';
CREATE INDEX incoming_payment_settlement_cycle_idx ON incoming_payment (settlement_cycle_id)
    WHERE settlement_cycle_id IS NOT NULL;
CREATE INDEX incoming_payment_received_idx ON incoming_payment (received_at DESC, id);

-- I1: and has one credit in the ledger, whatever the code does.
CREATE UNIQUE INDEX journal_entry_one_per_incoming_payment ON journal_entry (reference)
    WHERE reference LIKE 'incoming:%';

CREATE FUNCTION protect_incoming_payment() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    expected incoming_payment;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.state = 'SETTLED' THEN
            RAISE EXCEPTION 'incoming payment % is new and cannot be settled yet', NEW.id
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;
        IF NEW.state = 'CREDITED' AND NOT EXISTS (
                SELECT 1 FROM settlement_cycle c
                 WHERE c.id = NEW.settlement_cycle_id AND c.status = 'OPEN' AND c.currency = NEW.currency
                   AND NEW.decided_at >= c.opens_at AND NEW.decided_at < c.closes_at) THEN
            RAISE EXCEPTION 'incoming payment % credited at % does not belong in settlement cycle %',
                    NEW.id, NEW.decided_at, NEW.settlement_cycle_id
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.state = 'CREDITED' THEN
        expected := OLD;
        expected.state := 'SETTLED';
        IF NEW IS NOT DISTINCT FROM expected THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'incoming payment % is decided: it can be settled once, and nothing else about it changes', OLD.id
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$;

CREATE TRIGGER incoming_payment_protected BEFORE INSERT OR UPDATE OR DELETE ON incoming_payment
    FOR EACH ROW EXECUTE FUNCTION protect_incoming_payment();
CREATE TRIGGER incoming_payment_no_truncate BEFORE TRUNCATE ON incoming_payment
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

-- What happened to an incoming payment. Append only. REUSED_ID: the bank sent other content under the
-- same message id. It was refused, and it is kept because only the bank knows which one it meant.
CREATE TABLE incoming_payment_event (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    incoming_payment_id uuid        NOT NULL REFERENCES incoming_payment (id),
    what                text        NOT NULL CHECK (what IN ('CREDITED', 'REJECTED', 'SETTLED', 'REUSED_ID')),
    detail              text,
    payload             text,
    occurred_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT incoming_payment_event_keeps_other_content CHECK ((what = 'REUSED_ID') = (payload IS NOT NULL))
);

CREATE INDEX incoming_payment_event_payment_idx ON incoming_payment_event (incoming_payment_id, id);
CREATE UNIQUE INDEX incoming_payment_event_state_once ON incoming_payment_event (incoming_payment_id, what)
    WHERE what <> 'REUSED_ID';
CREATE UNIQUE INDEX incoming_payment_event_other_content_once ON incoming_payment_event (incoming_payment_id, md5(payload))
    WHERE what = 'REUSED_ID';
CREATE TRIGGER incoming_payment_event_append_only BEFORE UPDATE OR DELETE ON incoming_payment_event
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();

-- A cycle now nets both directions. payment_count and net_amount keep their meaning: payments that Settle
-- sent, and what the bank receives in the end. A bank that only sent payments has a negative net amount.
ALTER TABLE settlement_position
    DROP CONSTRAINT settlement_position_payment_count_check,
    ADD COLUMN incoming_count  integer NOT NULL DEFAULT 0,
    ADD COLUMN incoming_amount bigint  NOT NULL DEFAULT 0,
    ADD CONSTRAINT settlement_position_nets_payments CHECK (
        payment_count >= 0 AND incoming_count >= 0 AND payment_count + incoming_count > 0
        AND incoming_amount >= 0 AND (incoming_count > 0) = (incoming_amount > 0));

-- Statements list both directions as well. CRDT: the bank credited its customer, for a payment from
-- Settle. DBIT: it debited its customer, for a payment to Settle.
ALTER TABLE statement_line
    ADD COLUMN direction text NOT NULL DEFAULT 'CRDT' CHECK (direction IN ('CRDT', 'DBIT'));

-- REJECTED_HERE: the bank books a payment that Settle turned away.
ALTER TABLE reconciliation_item
    ADD COLUMN incoming_payment_id uuid REFERENCES incoming_payment (id),
    DROP CONSTRAINT reconciliation_item_result_check,
    ADD CONSTRAINT reconciliation_item_result_check CHECK (result IN (
        'MATCHED', 'UNKNOWN_PAYMENT', 'DUPLICATE_LINE', 'AMOUNT_MISMATCH', 'WRONG_ACCOUNT',
        'REFUNDED_HERE', 'REJECTED_HERE', 'NOT_CLEARED_HERE', 'MISSING_FROM_STATEMENT')),
    DROP CONSTRAINT reconciliation_item_names_its_subject,
    ADD CONSTRAINT reconciliation_item_names_its_subject CHECK (
        num_nonnulls(payment_id, incoming_payment_id) = CASE WHEN result = 'UNKNOWN_PAYMENT' THEN 0 ELSE 1 END
        AND (statement_line_id IS NULL) = (result = 'MISSING_FROM_STATEMENT')
        AND (rule IS NULL) = (statement_line_id IS NULL OR result = 'UNKNOWN_PAYMENT')
        AND (incoming_payment_id IS NULL OR result NOT IN ('REFUNDED_HERE', 'NOT_CLEARED_HERE'))
        AND (payment_id IS NULL OR result <> 'REJECTED_HERE'));
CREATE UNIQUE INDEX reconciliation_item_incoming_matched_once ON reconciliation_item (incoming_payment_id)
    WHERE result = 'MATCHED';
CREATE INDEX reconciliation_item_incoming_idx ON reconciliation_item (incoming_payment_id)
    WHERE incoming_payment_id IS NOT NULL;

GRANT SELECT, INSERT, UPDATE ON incoming_payment       TO settle_app;
GRANT SELECT, INSERT         ON incoming_payment_event TO settle_app;
