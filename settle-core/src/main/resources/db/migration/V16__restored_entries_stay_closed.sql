-- L3 in a restored database. A dump keeps created_in, and the new server counts transactions from
-- its own number, so one later transaction gets the number of an old entry. It cannot also have
-- started at the same time: now() is the start of the current transaction.
CREATE OR REPLACE FUNCTION stamp_journal_entry() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    NEW.created_in := pg_current_xact_id();
    NEW.created_at := now();
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION check_posting_entry_open() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM journal_entry
                WHERE id = NEW.journal_entry_id AND (created_in <> pg_current_xact_id() OR created_at <> now())) THEN
        RAISE EXCEPTION 'journal entry % is closed: post a new entry instead', NEW.journal_entry_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'posting_entry_open';
    END IF;
    RETURN NEW;
END;
$$;
