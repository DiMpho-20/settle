-- P3 and P4 in the database: what a payment is for never changes, its state only moves along the
-- allowed transitions, and it is never deleted. See docs/architecture/invariants.md.
--
-- Until now only the application kept to this, and the application's role may update the table.
-- PaymentState has the same transitions; PaymentRowProtectionTest compares the two.
CREATE FUNCTION protect_payment() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payment % is never deleted', OLD.id USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF (OLD.id, OLD.payer_account_id, OLD.payee_account_id, OLD.creditor_agent, OLD.creditor_account, OLD.creditor_name,
        OLD.amount, OLD.currency, OLD.reference, OLD.created_at, OLD.correlation_id, OLD.traceparent)
       IS DISTINCT FROM
       (NEW.id, NEW.payer_account_id, NEW.payee_account_id, NEW.creditor_agent, NEW.creditor_account, NEW.creditor_name,
        NEW.amount, NEW.currency, NEW.reference, NEW.created_at, NEW.correlation_id, NEW.traceparent) THEN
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

CREATE TRIGGER payment_protected BEFORE UPDATE OR DELETE ON payment
    FOR EACH ROW EXECUTE FUNCTION protect_payment();

CREATE TRIGGER payment_no_truncate BEFORE TRUNCATE ON payment
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
