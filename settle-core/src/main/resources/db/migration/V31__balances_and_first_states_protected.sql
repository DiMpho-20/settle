-- Two things the application's role could still do with one statement: change a balance without a
-- posting, and create a payment that is already in a later state. See docs/design/ledger-schema.md.

-- L4: a balance changes with a posting and in no other way. The database now keeps the cached balance
-- itself, and the application's role loses the right to write it.
CREATE FUNCTION apply_posting_to_balance() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = settle, pg_temp AS $$
BEGIN
    UPDATE account_balance
       SET balance = balance + NEW.amount, version = version + 1, updated_at = now()
     WHERE account_id = NEW.account_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'account % has no balance', NEW.account_id USING ERRCODE = 'foreign_key_violation';
    END IF;
    RETURN NULL;
END;
$$;
-- Otherwise a trigger on a temporary table could call it with postings that do not exist.
REVOKE EXECUTE ON FUNCTION apply_posting_to_balance() FROM PUBLIC;

CREATE TRIGGER posting_changes_balance
    AFTER INSERT ON posting
    FOR EACH ROW EXECUTE FUNCTION apply_posting_to_balance();

-- Also for the owner, like the rules about ledger history in V4. Depth 1 is a statement of its own,
-- depth 2 is the trigger above.
CREATE FUNCTION reject_balance_without_posting() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF pg_trigger_depth() < 2 THEN
        RAISE EXCEPTION 'the balance of account % changes only with a posting', NEW.account_id
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER account_balance_only_by_posting
    AFTER UPDATE OF balance ON account_balance
    FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance)
    EXECUTE FUNCTION reject_balance_without_posting();

-- The row comes with the account (V5), and starts at zero.
ALTER FUNCTION create_account_balance_row() SECURITY DEFINER SET search_path = settle, pg_temp;
REVOKE EXECUTE ON FUNCTION create_account_balance_row() FROM PUBLIC;
REVOKE INSERT, UPDATE ON account_balance FROM settle_app;
-- holder_floor is set when an account is opened and closed_at when it is closed (V30).
-- Locking a row needs the right to update some column.
GRANT UPDATE (holder_floor, closed_at, version) ON account_balance TO settle_app;

-- P3: V19 protects the steps of a payment. This protects the first one: a payment starts as received,
-- without an outcome, and reaches every other state through the allowed transitions.
CREATE FUNCTION payment_starts_received() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.state <> 'RECEIVED' OR NEW.journal_entry_id IS NOT NULL OR NEW.rejection_reason IS NOT NULL
       OR NEW.cleared_at IS NOT NULL OR NEW.settlement_cycle_id IS NOT NULL THEN
        RAISE EXCEPTION 'payment % is new and has to start as RECEIVED, without an outcome', NEW.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payment_starts_received
    BEFORE INSERT ON payment
    FOR EACH ROW EXECUTE FUNCTION payment_starts_received();
