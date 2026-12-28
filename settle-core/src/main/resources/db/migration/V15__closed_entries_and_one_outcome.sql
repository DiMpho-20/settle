-- Two rules the ledger relied on the application for. See docs/design/ledger-schema.md.

-- L3: a journal entry is written in one transaction and closed when it commits. V4 stops postings
-- from being changed or removed; this stops new ones from being added later.
--
-- xid8 numbers never repeat within one PostgreSQL cluster. A dump restored into another cluster keeps
-- the old numbers, so there an old entry is open again to the one transaction that has its number.
-- The default is evaluated once for all existing rows: this migration, which is over when it commits.
ALTER TABLE journal_entry
    ADD COLUMN created_in xid8 NOT NULL DEFAULT pg_current_xact_id();

-- Whatever the statement says, so that an entry cannot be left open for a later transaction.
CREATE FUNCTION stamp_journal_entry() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    NEW.created_in := pg_current_xact_id();
    RETURN NEW;
END;
$$;

CREATE TRIGGER journal_entry_stamped
    BEFORE INSERT ON journal_entry
    FOR EACH ROW EXECUTE FUNCTION stamp_journal_entry();

CREATE FUNCTION check_posting_entry_open() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM journal_entry
                WHERE id = NEW.journal_entry_id AND created_in <> pg_current_xact_id()) THEN
        RAISE EXCEPTION 'journal entry % is closed: post a new entry instead', NEW.journal_entry_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'posting_entry_open';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER posting_entry_open
    BEFORE INSERT ON posting
    FOR EACH ROW EXECUTE FUNCTION check_posting_entry_open();

-- P1: a payment is cleared or reversed, never both. If one already was, a person has to find out
-- which entry was wrong and correct it before upgrading, so stop and say which payments they are.
DO $$
DECLARE
    both_ways text;
BEGIN
    SELECT string_agg(reference, ', ') INTO both_ways
      FROM (SELECT reference FROM journal_entry
             WHERE entry_type IN ('PAYMENT_CLEARED', 'PAYMENT_REVERSED') AND reference LIKE 'payment:%'
             GROUP BY reference HAVING count(*) > 1 ORDER BY reference LIMIT 20) p;
    IF both_ways IS NOT NULL THEN
        RAISE EXCEPTION 'cannot upgrade: payments were both cleared and reversed: %', both_ways;
    END IF;
END;
$$;

CREATE UNIQUE INDEX journal_entry_cleared_or_reversed
    ON journal_entry (reference)
    WHERE entry_type IN ('PAYMENT_CLEARED', 'PAYMENT_REVERSED') AND reference LIKE 'payment:%';
