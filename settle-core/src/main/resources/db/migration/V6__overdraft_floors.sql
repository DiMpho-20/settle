-- Invariant L6: no account's balance passes its floor at any commit.
--
-- holder_floor is expressed from the account holder's point of view: 0 means "may not go
-- negative", -50000 means "may be overdrawn by 500.00", NULL means "no floor" (internal accounts).
-- normal_sign converts the stored debit-positive balance to the holder's view:
--   +1 for debit-normal accounts (ASSET, EXPENSE), -1 for credit-normal (LIABILITY, EQUITY, INCOME).
-- Both live on account_balance so a single-row CHECK can enforce the floor as a backstop to the
-- ledger's locked check.

ALTER TABLE account_balance
    ADD COLUMN normal_sign  smallint NOT NULL DEFAULT 1 CHECK (normal_sign IN (1, -1)),
    ADD COLUMN holder_floor bigint;

UPDATE account_balance b
   SET normal_sign = CASE WHEN a.type IN ('ASSET', 'EXPENSE') THEN 1 ELSE -1 END
  FROM account a
 WHERE a.id = b.account_id;

ALTER TABLE account_balance ALTER COLUMN normal_sign DROP DEFAULT;

ALTER TABLE account_balance
    ADD CONSTRAINT account_balance_within_floor
    CHECK (holder_floor IS NULL OR balance * normal_sign >= holder_floor);

CREATE OR REPLACE FUNCTION create_account_balance_row() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO account_balance (account_id, normal_sign)
    VALUES (NEW.id, CASE WHEN NEW.type IN ('ASSET', 'EXPENSE') THEN 1 ELSE -1 END);
    RETURN NULL;
END;
$$;
