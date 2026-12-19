# ADR-0008: Concurrency control policy for ledger postings

- **Status:** Proposed
- **Date:** 2026-12-19

## Context

Concurrent transfers on the same account must never lose updates (L4) or overdraw (L6). Hot accounts are normal in payments: merchant accounts, settlement accounts and in-transit suspense accounts receive many postings at once. The options were compared in a measured experiment ([concurrency-experiments.md](../design/concurrency-experiments.md)).

## Decision

1. Ledger postings run at **READ COMMITTED** and take **pessimistic row locks** (`SELECT … FOR UPDATE`) on every involved balance row **in ascending account id order** before checking floors and writing.
2. Every outermost transaction runs through `TransactionRunner`, which **retries SQLSTATE 40001 and 40P01** with jittered exponential backoff (max five attempts). With consistent lock ordering, deadlocks should not occur in ledger code; the retry is a safety net and covers other modules.
3. The database keeps **backstops** that hold regardless of application logic: the floor `CHECK` constraint, deferred balance triggers and append-only triggers.
4. **SERIALIZABLE** is reserved for transactions whose correctness depends on reads that row locks cannot cover (candidate: settlement computation in Phase 8), always with retries.
5. **Optimistic version columns** are not used for postings. The `version` column stays for observability and for possible use on low-contention aggregates.

## Alternatives considered

- **SERIALIZABLE everywhere.** Correct without reasoning about locks, but in the experiment over 80% of hot-account transfers failed after five attempts, and it aborted transactions on disjoint accounts (SSI false positives).
- **REPEATABLE READ + retries.** Correct, same collapse on hot accounts.
- **Optimistic versioning + retries.** Correct and fastest at low contention, but same collapse on hot accounts.
- **Advisory locks.** Equivalent to row locks but outside the data they protect; row locks are simpler to reason about.

## Consequences

- Hot-account throughput is bounded by serial commits on that account. If that becomes a limit, the known remedies are splitting hot accounts into sub-accounts or batching postings (Phase 10 partitioning analysis), not weaker isolation.
- Every new code path that writes balances must lock in ascending id order; the ledger API is the only writer, which keeps this in one place.
- A transfer is never rejected merely because of contention, which keeps "insufficient funds" the only business rejection a caller sees from concurrency.
