-- Invariant L3: the ledger is append only. Two independent layers:
--   1. The application role has no UPDATE, DELETE or TRUNCATE privilege on ledger history.
--   2. Triggers reject those operations even for the owner, so a migration or manual session
--      cannot rewrite history by accident.
-- Corrections are new, reversing journal entries.

CREATE FUNCTION reject_ledger_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% on % is not allowed: the ledger is append only; post a reversing entry instead',
            TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'insufficient_privilege';
END;
$$;

CREATE TRIGGER journal_entry_append_only
    BEFORE UPDATE OR DELETE ON journal_entry
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();

CREATE TRIGGER journal_entry_no_truncate
    BEFORE TRUNCATE ON journal_entry
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

CREATE TRIGGER posting_append_only
    BEFORE UPDATE OR DELETE ON posting
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();

CREATE TRIGGER posting_no_truncate
    BEFORE TRUNCATE ON posting
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

-- Application role. The password comes from a Flyway placeholder (simulator credentials only).
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'settle_app') THEN
        EXECUTE format('CREATE ROLE settle_app LOGIN PASSWORD %L', '${settle_app_password}');
    END IF;
END;
$$;

GRANT USAGE ON SCHEMA settle TO settle_app;
GRANT SELECT, INSERT         ON account         TO settle_app;
GRANT SELECT, INSERT, UPDATE ON account_balance TO settle_app;
GRANT SELECT, INSERT         ON journal_entry   TO settle_app;
GRANT SELECT, INSERT         ON posting         TO settle_app;
