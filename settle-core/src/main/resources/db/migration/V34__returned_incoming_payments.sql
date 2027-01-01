-- Returning a payment that another bank sent and that was credited. The return is an ordinary payment
-- to the account it came from, so it has the same ledger entries, retries, enquiries and settlement as
-- any other. This table says which payment returns which, who asked for it and why.
-- See docs/adr/0022-a-return-is-a-payment.md.

CREATE TABLE incoming_payment_return (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    incoming_payment_id uuid        NOT NULL REFERENCES incoming_payment (id),
    payment_id          uuid        NOT NULL UNIQUE REFERENCES payment (id),
    operator            text        NOT NULL CHECK (length(trim(operator)) BETWEEN 1 AND 100),
    reason              text        NOT NULL CHECK (length(trim(reason)) BETWEEN 1 AND 500),
    requested_at        timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX incoming_payment_return_incoming_idx ON incoming_payment_return (incoming_payment_id, id);

CREATE TRIGGER incoming_payment_return_append_only BEFORE UPDATE OR DELETE ON incoming_payment_return
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER incoming_payment_return_no_truncate BEFORE TRUNCATE ON incoming_payment_return
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

-- I4: a payment is returned at most once, to where it came from, in full. Another attempt is possible
-- only after one that ended without moving money. REJECTED and REVERSED are final, so an attempt that
-- has failed cannot succeed later.
CREATE FUNCTION protect_incoming_payment_return() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    original incoming_payment;
BEGIN
    SELECT * INTO original FROM incoming_payment WHERE id = NEW.incoming_payment_id FOR NO KEY UPDATE;
    IF original.state NOT IN ('CREDITED', 'SETTLED') THEN
        RAISE EXCEPTION 'incoming payment % was never credited, so there is nothing to return', original.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF EXISTS (SELECT 1 FROM incoming_payment_return r JOIN payment p ON p.id = r.payment_id
                WHERE r.incoming_payment_id = NEW.incoming_payment_id AND p.state NOT IN ('REJECTED', 'REVERSED')) THEN
        RAISE EXCEPTION 'incoming payment % is being returned already', original.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM payment p
                    WHERE p.id = NEW.payment_id AND p.payer_account_id = original.account_id
                      AND p.creditor_agent = original.participant_code AND p.creditor_account = original.debtor_account
                      AND p.amount = original.amount AND p.currency = original.currency) THEN
        RAISE EXCEPTION 'payment % does not return incoming payment %', NEW.payment_id, original.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER incoming_payment_return_protected BEFORE INSERT ON incoming_payment_return
    FOR EACH ROW EXECUTE FUNCTION protect_incoming_payment_return();

GRANT SELECT, INSERT ON incoming_payment_return TO settle_app;
