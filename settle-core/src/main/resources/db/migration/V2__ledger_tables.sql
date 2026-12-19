-- Ledger core tables. See docs/design/ledger-schema.md.
-- Amounts are signed bigint minor units: debit positive, credit negative.

CREATE TABLE account (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code        text        NOT NULL UNIQUE,
    name        text        NOT NULL,
    type        text        NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    currency    char(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE account_balance (
    account_id  bigint      PRIMARY KEY REFERENCES account (id),
    balance     bigint      NOT NULL DEFAULT 0,
    version     bigint      NOT NULL DEFAULT 0,
    updated_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE journal_entry (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entry_type  text        NOT NULL CHECK (entry_type ~ '^[A-Z][A-Z_]*$'),
    reference   text,
    description text,
    currency    char(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX journal_entry_reference_idx ON journal_entry (reference) WHERE reference IS NOT NULL;

CREATE TABLE posting (
    id               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    journal_entry_id bigint NOT NULL REFERENCES journal_entry (id),
    account_id       bigint NOT NULL REFERENCES account (id),
    amount           bigint NOT NULL CHECK (amount <> 0)
);

CREATE INDEX posting_journal_entry_idx ON posting (journal_entry_id);
CREATE INDEX posting_account_idx ON posting (account_id, id);
