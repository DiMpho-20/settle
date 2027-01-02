# Ledger schema design

Physical design for the Phase 1 ledger core. Concepts are defined in [the domain model](../architecture/domain-model.md); the rules enforced here are in [the invariants specification](../architecture/invariants.md).

All tables live in the `settle` schema. Migrations run as the schema owner; the application connects as `settle_app`, a role with only the privileges it needs.

## Sign convention

Every posting carries a **signed** amount in minor units: **debit is positive, credit is negative**. A journal entry balances when its postings sum to zero. The stored balance of an account is the plain sum of its postings, so it is positive for debit-normal accounts (assets, expenses) and negative for credit-normal accounts (liabilities, equity, income). The ledger API converts to a holder-facing balance using the account type's normal side; nothing else in Settle handles signs.

## Tables

```mermaid
erDiagram
    ACCOUNT ||--|| ACCOUNT_BALANCE : "cached by"
    ACCOUNT ||--o{ POSTING : "posted to"
    JOURNAL_ENTRY ||--|{ POSTING : contains

    ACCOUNT {
        bigint id PK
        text code UK
        text name
        text type "ASSET | LIABILITY | EQUITY | INCOME | EXPENSE"
        char3 currency "ISO 4217"
        timestamptz created_at
    }
    ACCOUNT_BALANCE {
        bigint account_id PK, FK
        bigint balance "sum of postings, debit-positive"
        bigint version
        smallint normal_sign "1 or -1"
        bigint holder_floor "null: no floor"
        timestamptz updated_at
    }
    JOURNAL_ENTRY {
        bigint id PK
        text entry_type
        text reference "e.g. payment id, nullable"
        text description
        char3 currency
        timestamptz created_at
        xid8 created_in "the transaction that wrote it"
    }
    POSTING {
        bigint id PK
        bigint journal_entry_id FK
        bigint account_id FK
        bigint amount "non-zero, debit-positive"
    }
```

| Table | Column | Type | Null | Notes |
|---|---|---|---|---|
| `account` | `id` | `bigint` identity | no | Primary key |
| | `code` | `text` | no | Unique, human-readable (e.g. `CUST-000001`, `IN-TRANSIT-ZAR`) |
| | `name` | `text` | no | |
| | `type` | `text` | no | `CHECK` in the five account types |
| | `currency` | `char(3)` | no | `CHECK (currency ~ '^[A-Z]{3}$')` |
| | `created_at` | `timestamptz` | no | Default `now()` |
| `account_balance` | `account_id` | `bigint` | no | Primary key, FK to `account` |
| | `balance` | `bigint` | no | Default 0 |
| | `version` | `bigint` | no | Incremented on every change; used for optimistic-locking experiments in Phase 2 |
| | `updated_at` | `timestamptz` | no | |
| `journal_entry` | `id` | `bigint` identity | no | Primary key |
| | `entry_type` | `text` | no | `ON_US_TRANSFER`, `PAYMENT_ACCEPTED`, `PAYMENT_CLEARED`, `PAYMENT_REVERSED`, `SETTLEMENT`, `SIMULATED_DEPOSIT`, `SIGN_UP_CREDIT` or `ACCOUNT_CLOSED` |
| | `reference` | `text` | yes | Link to the causing record; a payment has at most one entry of each type (P1) |
| | `description` | `text` | yes | |
| | `currency` | `char(3)` | no | All postings must be in this currency |
| | `created_at` | `timestamptz` | no | The start of the transaction that wrote the entry, set by a trigger |
| | `created_in` | `xid8` | no | The transaction that wrote the entry, set by a trigger. Only that transaction can add postings |
| `posting` | `id` | `bigint` identity | no | Primary key |
| | `journal_entry_id` | `bigint` | no | FK, indexed |
| | `account_id` | `bigint` | no | FK, indexed with `id` for balance rebuilds and statements |
| | `amount` | `bigint` | no | `CHECK (amount <> 0)` |

Overdraft floors (L6) are on `account_balance` (`holder_floor`, `normal_sign`, V6), so that one `CHECK` sees the balance and its floor in the same row. A customer account is a liability account whose code starts with `CUST-`. Somebody who signed up also has a row in `customer`, the only place for their name and email (V30, [ADR-0031](../adr/0031-customer-accounts.md)). When they delete it, `account_balance.closed_at` is set, and the empty account takes no more entries.

### Every other table

| Tables | Hold | Since |
|---|---|---|
| `payment`, `payment_transition`, `reversal` | Payments, each change of state, and the link from a refund to what it undoes | V7, V9 |
| `idempotency_key` | The key, the fingerprint of its request and the stored response | V8 |
| `participant`, `payment_instruction`, `payment_attempt` | Banks, what was sent to them, and how each delivery and enquiry ended | V9 |
| `inbound_message` | Every report from a bank, by its message id | V9 |
| `outbox_event`, `operator_action` | What has to be sent, and what operators did about it | V11 |
| `settlement_cycle`, `settlement_position` | Cycles and what each bank receives | V12 |
| `participant_statement`, `statement_line`, `reconciliation_item`, `reconciliation_resolution` | Statements, their lines, what each was matched with, and how a difference was closed | V12 |
| `incoming_payment`, `incoming_payment_event` | Payments from other banks, and the history of each | V23 |
| `incoming_payment_return` | Which payment sends an incoming one back, who asked for it and why | V34 |
| `settlement_instruction` | The request to the central bank for each closed cycle | V35 |
| `central_bank_settlement`, `central_bank_position`, `central_bank_behaviour` | The simulated central bank's own books. Settle only compares them | V35 |
| `refused_statement` | Statements that could not be used | V18 |
| `customer` | People who signed up: name, email, password hash and the code of their account | V30 |
| `customer_payment_note` | What a customer wrote beside their own payment. It goes when the customer goes | V36 |

Columns and constraints are in the migrations, in `settle-core/src/main/resources/db/migration`.

## How each invariant is enforced

| Invariant | Mechanism | Where |
|---|---|---|
| **L1** balanced, ≥ 2 postings | Deferred constraint triggers check, at commit, that each touched entry's postings sum to zero and number at least two; another on `journal_entry` rejects entries with no postings | `V3__ledger_integrity.sql` |
| **L2** single currency | `BEFORE INSERT` trigger on `posting` rejects a posting whose account currency differs from the entry currency | `V3__ledger_integrity.sql` |
| **L3** append only | (1) `settle_app` has only `SELECT, INSERT` on `journal_entry` and `posting`; (2) `BEFORE UPDATE OR DELETE` row triggers and a `BEFORE TRUNCATE` trigger raise errors even for the owner; (3) a `BEFORE INSERT` trigger on `posting` refuses a posting outside the transaction that created its entry | `V4__append_only.sql`, `V15__closed_entries_and_one_outcome.sql`, `V16__restored_entries_stay_closed.sql` |
| **P1** cleared or reversed, never both | Partial unique index on `reference` over the two entry types. It also holds between simultaneous transactions: the second waits, then fails | `V15__closed_entries_and_one_outcome.sql` |
| **L4** cached balance = sum of postings | A trigger creates each account's balance row on insert, and another adds each posting to it. `settle_app` cannot write balances; the invariant checker verifies | `V5__account_balance_row.sql`, `V31__balances_and_first_states_protected.sql`, checker |
| **L5** conservation per currency | Follows from L1; checked independently by the invariant checker | Checker |

### Why constraint triggers, not a `CHECK`

A `CHECK` sees one row. "Postings sum to zero" is a property of a *group* of rows that are inserted one at a time, so it can only be checked once all of them are in. A `DEFERRABLE INITIALLY DEFERRED` constraint trigger runs at commit, after the whole entry is written, and aborts the transaction if the entry is unbalanced.

### How an entry is closed

An entry with two postings could once be given two more in a later transaction, as long as those also summed to zero. The entry still balanced, but history had changed. Now each entry records the transaction that wrote it (`created_in`), and a posting is accepted only in that transaction. A trigger sets the value, so a statement cannot choose another. Corrections are still possible, as new entries.

Transaction numbers belong to one PostgreSQL cluster. After a dump is restored into another one, a later transaction there can get the number of an old entry. The trigger therefore also compares the start time of the transaction with the entry's `created_at` (V16). A restored entry stays closed, and restoring needs no extra step.

If a database already holds a payment that was both cleared and reversed, V15 stops and names it. It changes nothing, because only a person can say which entry was wrong.

### How balances are kept

A trigger adds each posting to its account's `account_balance` (V31), so a balance cannot differ from its postings. The application's role has no right to write a balance, and a change that does not come from a posting is refused for the owner as well.

A trigger alone would take row locks in the order of the postings, and transfers in opposite directions would deadlock. The ledger API therefore still locks the balance rows first with `SELECT … FOR UPDATE`, in ascending account id order, and checks the floors under those locks. See [ADR-0020](../adr/0020-the-database-keeps-the-cached-balances.md).

## Invariant checker

`dev.settle.core.invariants.InvariantChecker` holds read-only queries that return the rows violating an invariant. For the ledger these are L1, L2, L4, L5 and L6; the others cover payments, messages, settlement and reconciliation. For payments it also knows which account each type of entry must debit and credit:

| Entry | Debit | Credit |
|---|---|---|
| `ON_US_TRANSFER` | Payer | Payee |
| `PAYMENT_ACCEPTED` | Payer | `IN-TRANSIT-{currency}` |
| `PAYMENT_CLEARED` | `IN-TRANSIT-{currency}` | `DUE-TO-{bank}-{currency}` |
| `PAYMENT_REVERSED` | `IN-TRANSIT-{currency}` | Payer |
| `SETTLEMENT` | `DUE-TO-{bank}-{currency}` | `SETTLEMENT-{currency}` |

An integration-test extension runs it after every test. It caught a real gap while being built: a raw-SQL test fixture created an account without a balance row, which led to `V5__account_balance_row.sql`.

## Posting algorithm (Phase 1)

1. Validate the request in memory: ≥ 2 postings, no zero amounts, sum is zero.
2. `SELECT … FROM account_balance JOIN account … WHERE account_id IN (…) ORDER BY account_id FOR UPDATE`.
3. Check every account exists and has the entry's currency (the database re-checks).
4. Insert the journal entry, then its postings. The database adds each one to its account's balance.
5. Commit; deferred triggers verify L1.
