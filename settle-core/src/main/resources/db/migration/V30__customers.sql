-- People who sign up and get an account of their own. See ADR-0031.

-- The only place for a customer's name and email. Nothing else in the database repeats them, so deleting
-- the row is enough to forget the person. The ledger knows the account by its code.
CREATE TABLE customer (
    id            uuid        PRIMARY KEY,
    first_name    text        NOT NULL CHECK (length(first_name) BETWEEN 1 AND 24),
    email         text        NOT NULL CHECK (length(email) BETWEEN 3 AND 254),
    password_hash text        NOT NULL CHECK (password_hash LIKE '{%}%'), -- never a plain password: the encoder names its method
    -- The row comes before the account, so that a repeated sign-up stops before it opens one. Both exist at commit.
    account_code  text        NOT NULL UNIQUE REFERENCES account (code) DEFERRABLE INITIALLY DEFERRED,
    created_at    timestamptz NOT NULL DEFAULT now()
);

-- Ann@example.com and ann@example.com are one person.
CREATE UNIQUE INDEX customer_email_once ON customer (lower(email));

GRANT SELECT, INSERT, DELETE ON customer TO settle_app;

-- One credit when the account opens and one debit when it closes, whatever the code does.
CREATE UNIQUE INDEX journal_entry_one_per_customer_account_and_type ON journal_entry (entry_type, reference)
    WHERE reference LIKE 'customer-account:%';
-- For the limit on sign-ups in a day. It counts accounts that have been deleted since.
CREATE INDEX journal_entry_sign_up_idx ON journal_entry (created_at) WHERE entry_type = 'SIGN_UP_CREDIT';

-- A closed account is empty and stays so. It is on this row because every entry locks it.
ALTER TABLE account_balance
    ADD COLUMN closed_at timestamptz,
    ADD CONSTRAINT account_balance_closed_is_empty CHECK (closed_at IS NULL OR balance = 0);

-- What came in for a customer.
CREATE INDEX payment_payee_idx ON payment (payee_account_id, created_at) WHERE payee_account_id IS NOT NULL;
CREATE INDEX incoming_payment_account_idx ON incoming_payment (account_id, decided_at) WHERE account_id IS NOT NULL;
