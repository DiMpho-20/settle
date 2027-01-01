# ADR-0005: Append-only double-entry ledger in integer minor units

- **Status:** Accepted
- **Date:** 2026-12-19

## Context

A mutable `balance` column updated in place cannot explain itself, is easy to corrupt with lost updates and makes audits and reconciliation impossible to prove.

## Decision

- Money is stored as `bigint` minor units with an ISO 4217 currency; floating point is never used.
- Every financial event is a **journal entry** of at least two **postings** whose signed amounts sum to zero (debit positive, credit negative).
- Journal entries and postings are **append only**. Corrections and reversals are new, linked entries.
- Balances are **derived** from postings. A cached balance per account is updated in the same transaction (since V31 by a trigger, [ADR-0020](0020-the-database-keeps-the-cached-balances.md)) for fast reads and overdraft checks, and can always be rebuilt and verified.
- Entries post to accounts of one currency until FX is introduced.
- The payment lifecycle is stored separately from the ledger; payments reference the entries they cause.

## Alternatives considered

- **Mutable balances only**: rejected; cannot prove correctness.
- **Balances computed on every read with no cache**: correct but slow for hot accounts and makes overdraft checks expensive under locks. Kept as the verification path.
- **`numeric` amounts**: viable, but integer minor units make the "no fractional cents" rule structural.

## Consequences

- Every balance is provable from history (invariant L4).
- Storage grows with every movement; acceptable for this scope. Snapshotting is a later concern.
- Sign conventions must be handled carefully and tested in one place.
