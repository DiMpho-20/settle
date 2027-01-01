-- A payment can ask for a shorter life of its instruction than Settle's setting. The failure lab does, so
-- that a run takes seconds although the online installation gives a sleeping bank minutes.
ALTER TABLE payment ADD COLUMN instruction_lifetime_ms integer CHECK (instruction_lifetime_ms > 0);

-- As in V19, with the new column among what never changes.
CREATE OR REPLACE FUNCTION protect_payment() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payment % is never deleted', OLD.id USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF (OLD.id, OLD.payer_account_id, OLD.payee_account_id, OLD.creditor_agent, OLD.creditor_account, OLD.creditor_name,
        OLD.amount, OLD.currency, OLD.reference, OLD.created_at, OLD.correlation_id, OLD.traceparent,
        OLD.instruction_lifetime_ms)
       IS DISTINCT FROM
       (NEW.id, NEW.payer_account_id, NEW.payee_account_id, NEW.creditor_agent, NEW.creditor_account, NEW.creditor_name,
        NEW.amount, NEW.currency, NEW.reference, NEW.created_at, NEW.correlation_id, NEW.traceparent,
        NEW.instruction_lifetime_ms) THEN
        RAISE EXCEPTION 'what payment % was made for cannot be changed', OLD.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF NEW.state = OLD.state THEN
        IF (OLD.journal_entry_id, OLD.rejection_reason) IS DISTINCT FROM (NEW.journal_entry_id, NEW.rejection_reason) THEN
            RAISE EXCEPTION 'the outcome of payment % cannot be changed without a transition', OLD.id
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;
    ELSIF (OLD.state, NEW.state) NOT IN (
            ('RECEIVED', 'REJECTED'), ('RECEIVED', 'ACCEPTED'), ('RECEIVED', 'COMPLETED'),
            ('ACCEPTED', 'ROUTED'), ('ACCEPTED', 'UNKNOWN'),
            ('ROUTED', 'UNKNOWN'), ('ROUTED', 'CLEARED'), ('ROUTED', 'REVERSED'),
            ('UNKNOWN', 'ROUTED'), ('UNKNOWN', 'CLEARED'), ('UNKNOWN', 'REVERSED'),
            ('CLEARED', 'SETTLED')) THEN
        RAISE EXCEPTION 'payment % cannot move from % to %', OLD.id, OLD.state, NEW.state
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;


-- LOST: the bank no longer has its books for the cycle, so it is not asked again.
ALTER TABLE refused_statement
    DROP CONSTRAINT refused_statement_kind_check,
    ADD CONSTRAINT refused_statement_kind_check CHECK (kind IN ('UNREADABLE', 'TOO_LARGE', 'INVALID', 'LOST'));
