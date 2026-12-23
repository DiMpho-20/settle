# ADR-0004: PostgreSQL as the system of record

- **Status:** Accepted
- **Date:** 2026-12-19

## Context

Financial correctness depends on atomic transactions, durable commits, row-level locking, configurable isolation and constraints that hold even if application code has a bug.

## Decision

Use PostgreSQL as the single system of record for the ledger, payments, idempotency keys, the outbox and settlement. Enforce invariants in the database wherever practical:

- `NOT NULL`, `CHECK` and foreign key constraints on every financial table.
- Unique constraints for exactly-once effects (e.g. one acceptance entry per payment, one settlement entry per cycle, one inbound message per message id).
- A deferred constraint trigger that rejects unbalanced journal entries at commit.
- A database role for the application without `UPDATE`/`DELETE` on ledger tables, plus blocking triggers.

## Alternatives considered

- **MySQL**: viable, but PostgreSQL's deferred constraints, `SKIP LOCKED`, SERIALIZABLE (SSI) implementation and `LISTEN/NOTIFY` fit this project better.
- **A dedicated ledger database (e.g. TigerBeetle)**: purpose-built and fast, but would hide the mechanisms this project aims to demonstrate. Worth mentioning as a comparison in the docs.

## Consequences

- One store to back up, reason about and test against.
- Invariants hold even when application code is wrong, which tests can demonstrate directly.
- Horizontal write scaling is limited; acceptable for a simulator and discussed as a later extension.
