-- Every account gets its cached balance row in the same statement that creates it, so no code
-- path (application, fixture or manual SQL) can leave an account without one (supports L4).

CREATE FUNCTION create_account_balance_row() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO account_balance (account_id) VALUES (NEW.id);
    RETURN NULL;
END;
$$;

CREATE TRIGGER account_balance_row
    AFTER INSERT ON account
    FOR EACH ROW EXECUTE FUNCTION create_account_balance_row();

-- Backfill any accounts created before this migration.
INSERT INTO account_balance (account_id)
SELECT a.id FROM account a LEFT JOIN account_balance b ON b.account_id = a.id WHERE b.account_id IS NULL;
