-- Invariants L1 (balanced entries with at least two postings) and L2 (one currency per entry).
-- See docs/INVARIANTS.md and docs/design/ledger-schema.md.

-- L1: checked at commit, once every posting of the entry has been inserted.
CREATE FUNCTION assert_journal_entry_balanced(entry_id bigint) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE
    posting_count integer;
    total         numeric;
BEGIN
    SELECT count(*), coalesce(sum(amount), 0)
      INTO posting_count, total
      FROM posting
     WHERE journal_entry_id = entry_id;

    IF posting_count < 2 THEN
        RAISE EXCEPTION 'journal entry % has % posting(s); at least 2 are required', entry_id, posting_count
            USING ERRCODE = 'check_violation', CONSTRAINT = 'journal_entry_min_postings';
    END IF;

    IF total <> 0 THEN
        RAISE EXCEPTION 'journal entry % is unbalanced: postings sum to %', entry_id, total
            USING ERRCODE = 'check_violation', CONSTRAINT = 'journal_entry_balanced';
    END IF;
END;
$$;

CREATE FUNCTION check_posting_entry_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM assert_journal_entry_balanced(NEW.journal_entry_id);
    RETURN NULL;
END;
$$;

CREATE FUNCTION check_new_entry_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM assert_journal_entry_balanced(NEW.id);
    RETURN NULL;
END;
$$;

-- Fires at commit for every inserted posting (re-checks the whole entry each time; entries are small).
CREATE CONSTRAINT TRIGGER posting_entry_balanced
    AFTER INSERT ON posting
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_posting_entry_balanced();

-- Catches entries committed with no postings at all, which the posting trigger never sees.
CREATE CONSTRAINT TRIGGER journal_entry_has_postings
    AFTER INSERT ON journal_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_new_entry_balanced();

-- L2: every posting's account must use the entry's currency. Checked immediately on insert.
CREATE FUNCTION check_posting_currency() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    entry_currency   char(3);
    account_currency char(3);
BEGIN
    SELECT currency INTO entry_currency FROM journal_entry WHERE id = NEW.journal_entry_id;
    SELECT currency INTO account_currency FROM account WHERE id = NEW.account_id;

    IF entry_currency IS DISTINCT FROM account_currency THEN
        RAISE EXCEPTION 'posting to account % in % does not match journal entry % currency %',
                NEW.account_id, account_currency, NEW.journal_entry_id, entry_currency
            USING ERRCODE = 'check_violation', CONSTRAINT = 'posting_currency_matches_entry';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER posting_currency_matches_entry
    BEFORE INSERT ON posting
    FOR EACH ROW EXECUTE FUNCTION check_posting_currency();
