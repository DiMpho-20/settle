# Concurrency control experiment

How should a ledger transfer protect balances from concurrent updates? This experiment runs the same transfer under five strategies and records correctness and throughput. The decision it supports is [ADR-0008](../adr/0008-concurrency-control-policy.md).

Reproduce with:

```bash
./mvnw -pl settle-core test -Pbenchmark   # writes settle-core/target/concurrency-benchmark.md
```

Source: `ConcurrencyStrategyBenchmarkTest` and `ReadModifyWriteTransfer` in `settle-core/src/test/java/dev/settle/core/concurrency/`.

## Strategies

| Strategy | How it works |
|---|---|
| **Locks** (Settle) | READ COMMITTED; `SELECT … FOR UPDATE` on the balance rows in ascending account id order; then insert postings and update balances |
| **Naive** | READ COMMITTED; read balances without locks, compute in Java, write the computed value |
| **REPEATABLE READ** | Naive logic at REPEATABLE READ. PostgreSQL aborts the second writer of a row with SQLSTATE 40001; `TransactionRunner` retries (max 5 attempts) |
| **SERIALIZABLE** | Naive logic at SERIALIZABLE (PostgreSQL's serializable snapshot isolation); aborted transactions retried the same way |
| **Optimistic** | READ COMMITTED; `UPDATE … WHERE version = :readVersion`; zero rows updated is treated as a conflict and retried the same way |

## Workloads

- **hot**: 32 threads × 25 transfers, all paying out of the *same* account (worst-case contention, like a merchant or a settlement account).
- **spread**: 32 threads × 25 transfers, each thread on its own pair of accounts (no logical contention).

## Results

Median of three rounds. Run on 2026-12-19 in a 4 vCPU Intel Xeon cloud container with 15 GB RAM, JDK 25, PostgreSQL 18 in Docker on the same host. "Gave up" means the transfer still conflicted after five attempts and was returned to the caller as a failure. Transfers/s counts successful transfers only. Absolute numbers depend heavily on hardware; the relative picture is the point.

| Strategy | Workload | Succeeded / 800 | Gave up | Retries | Transfers/s | Invariant violations |
|---|---|---|---|---|---|---|
| Locks (Settle) | hot | 800 | 0 | 0 | 522 | none |
| Naive | hot | 800 | 0 | 0 | 1080 | **L4, L5: lost updates** |
| REPEATABLE READ | hot | 149 | 651 | 179 | 449 | none |
| SERIALIZABLE | hot | 124 | 676 | 186 | 405 | none |
| Optimistic | hot | 134 | 666 | 178 | 510 | none |
| Locks (Settle) | spread | 800 | 0 | 0 | 1777 | none |
| Naive | spread | 800 | 0 | 0 | 1968 | none (no contention, so the bug is invisible) |
| REPEATABLE READ | spread | 800 | 0 | 0 | 1763 | none |
| SERIALIZABLE | spread | 800 | 0 | 190 | 1308 | none |
| Optimistic | spread | 800 | 0 | 0 | 1937 | none |

## What the numbers say

1. **The naive version is fastest and wrong.** Under contention it silently loses updates; without contention it looks perfect, which is why such bugs survive ordinary testing.
2. **Pessimistic locking is the only strategy that completed every hot-account transfer.** Transactions queue on the row lock instead of failing, so throughput on one hot account is bounded by how fast one transaction commits, but nothing is rejected.
3. **Abort-and-retry strategies collapse on a hot account.** REPEATABLE READ, SERIALIZABLE and optimistic versioning all stay correct, but with 32 writers on one row most transactions lose repeatedly and exhaust their retries: over 80% of transfers failed. More retries would convert failures into latency and wasted work, not throughput.
4. **SERIALIZABLE retries even without logical contention.** On the spread workload it aborted about 190 transactions that touched disjoint accounts. These are false positives from SSI's coarse-grained predicate locks (for example on shared index pages of `journal_entry` and `posting`). Correct, but it costs about 25% throughput here.
5. **On low contention the strategies are close.** Optimistic and REPEATABLE READ are slightly faster than locking when conflicts are rare.

## Limits of this experiment

- A single machine with the database co-located; network latency to the database would lengthen lock hold times and widen the gap for hot accounts.
- One transfer per transaction with tiny amounts and no floors; floors would add aborts for the retry strategies.
- Retry limit fixed at five with 5 ms jittered exponential backoff.
