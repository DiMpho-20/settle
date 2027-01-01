-- Settle pays the net amounts of a cycle at the central bank, and the cycle is settled only once the
-- central bank has confirmed it. See docs/adr/0023-settled-when-the-central-bank-says-so.md.

-- When Settle first asked. From then on nothing joins the cycle, because its amounts are with the central bank.
ALTER TABLE settlement_cycle ADD COLUMN closed_at timestamptz;

-- What Settle knows about its request for a cycle. A cycle in which nothing cleared needs none, and the
-- cycles settled before this migration have none.
CREATE TABLE settlement_instruction (
    cycle_id        bigint PRIMARY KEY REFERENCES settlement_cycle (id),
    state           text        NOT NULL DEFAULT 'ASKING' CHECK (state IN ('ASKING', 'REFUSED', 'CONFIRMED')),
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    -- Why there is no confirmation yet: the reason for a refusal, or what happened to the answer.
    problem         text,
    asked_at        timestamptz NOT NULL,
    last_attempt_at timestamptz,
    next_attempt_at timestamptz NOT NULL,
    confirmed_at    timestamptz,
    CHECK ((state = 'CONFIRMED') = (confirmed_at IS NOT NULL))
);

-- S4: no settlement entry without the central bank's confirmation.
CREATE OR REPLACE FUNCTION protect_settlement_cycle() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.status = 'SETTLED'
       OR (OLD.currency, OLD.business_date, OLD.opens_at, OLD.closes_at)
          IS DISTINCT FROM (NEW.currency, NEW.business_date, NEW.opens_at, NEW.closes_at) THEN
        RAISE EXCEPTION 'settlement cycle % can only be settled once, and never moved or deleted', OLD.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF OLD.closed_at IS NOT NULL AND OLD.closed_at IS DISTINCT FROM NEW.closed_at THEN
        RAISE EXCEPTION 'settlement cycle % is closed and stays closed', OLD.id USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF NEW.journal_entry_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM settlement_instruction i WHERE i.cycle_id = NEW.id AND i.state = 'CONFIRMED') THEN
        RAISE EXCEPTION 'the central bank has not confirmed settlement cycle %', OLD.id USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION protect_settlement_instruction() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'the request for settlement cycle % % be changed', OLD.cycle_id,
            CASE WHEN OLD.state = 'CONFIRMED' THEN 'is confirmed and cannot' ELSE 'cannot' END
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$;
CREATE TRIGGER settlement_instruction_confirmed_is_final BEFORE UPDATE ON settlement_instruction
    FOR EACH ROW WHEN (OLD.state = 'CONFIRMED' OR OLD.cycle_id <> NEW.cycle_id) EXECUTE FUNCTION protect_settlement_instruction();
CREATE TRIGGER settlement_instruction_stays BEFORE DELETE ON settlement_instruction
    FOR EACH ROW EXECUTE FUNCTION protect_settlement_instruction();

-- S3: nothing joins a cycle whose amounts are with the central bank.
CREATE OR REPLACE FUNCTION check_payment_cycle() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.settlement_cycle_id IS NOT NULL THEN
        IF (OLD.settlement_cycle_id, OLD.cleared_at) IS DISTINCT FROM (NEW.settlement_cycle_id, NEW.cleared_at) THEN
            RAISE EXCEPTION 'payment % already belongs to settlement cycle %', OLD.id, OLD.settlement_cycle_id
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;
    ELSIF NEW.settlement_cycle_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM settlement_cycle c
             WHERE c.id = NEW.settlement_cycle_id AND c.status = 'OPEN' AND c.closed_at IS NULL AND c.currency = NEW.currency
               AND NEW.cleared_at >= c.opens_at AND NEW.cleared_at < c.closes_at) THEN
        RAISE EXCEPTION 'payment % cleared at % does not belong in settlement cycle %',
                NEW.id, NEW.cleared_at, NEW.settlement_cycle_id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION check_incoming_payment_cycle() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM settlement_cycle c WHERE c.id = NEW.settlement_cycle_id AND c.closed_at IS NOT NULL) THEN
        RAISE EXCEPTION 'incoming payment % does not belong in settlement cycle %, which is closed', NEW.id, NEW.settlement_cycle_id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER incoming_payment_joins_an_open_cycle BEFORE INSERT ON incoming_payment
    FOR EACH ROW WHEN (NEW.settlement_cycle_id IS NOT NULL) EXECUTE FUNCTION check_incoming_payment_cycle();

-- The simulated central bank's own books. Settle reads them only in the invariant check, where both
-- sides have to agree.
CREATE TABLE central_bank_settlement (
    reference  text PRIMARY KEY,
    currency   char(3)     NOT NULL,
    settled_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE central_bank_position (
    reference  text   NOT NULL REFERENCES central_bank_settlement (reference),
    bank_code  text   NOT NULL,
    net_amount bigint NOT NULL,
    PRIMARY KEY (reference, bank_code)
);
CREATE TRIGGER central_bank_position_append_only BEFORE UPDATE OR DELETE ON central_bank_position
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();

-- How it behaves for the next requests. One row.
CREATE TABLE central_bank_behaviour (
    only_one boolean PRIMARY KEY DEFAULT true CHECK (only_one),
    scenario text    NOT NULL DEFAULT 'NORMAL' CHECK (scenario IN ('NORMAL', 'LOSE_ANSWER', 'STAY_SILENT', 'REFUSE')),
    requests integer NOT NULL DEFAULT 0 CHECK (requests >= 0)
);
INSERT INTO central_bank_behaviour DEFAULT VALUES;

GRANT SELECT, INSERT, UPDATE ON settlement_instruction TO settle_app;
GRANT SELECT, INSERT, DELETE ON central_bank_settlement TO settle_app;
GRANT SELECT, INSERT ON central_bank_position TO settle_app;
GRANT SELECT, UPDATE ON central_bank_behaviour TO settle_app;
