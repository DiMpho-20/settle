# ADR-0014: Waits for locks and connections are bounded, and money in transit cannot use every connection

- **Status:** Proposed
- **Date:** 2026-12-27

## Context

Only the wait for an idempotency key had a limit. Every other wait for a row lock was endless, and a request waited 30 seconds for a free connection. All payments to other banks, and all their clearings and refunds, lock the balance row of one in-transit account per currency. If something held that row, such as a forgotten transaction in a database tool, each of them took a connection and waited. With ten waiting, nothing else in Settle could use the database, although a payment between two of Settle's own customers never needs that row.

There were two further faults. A lock wait inside a payment was reported as `409 idempotency-request-in-progress`, which was untrue. All other temporary problems were reported as `500 internal-error`, which tells a client that trying again is pointless.

## Decision

- **Every connection of the pool has limits**, set when it connects and enforced by PostgreSQL: `lock_timeout` 2 s, `statement_timeout` 30 s and `idle_in_transaction_session_timeout` 30 s. Waiting for a free connection ends after 5 s. Flyway uses its own connection without these limits, because a migration may rightly take longer. Neither does a database tool, so a person can still hold a lock for as long as they like. The limits protect whoever waits for it.
- **At most six transactions work on money in transit at once** (`settle.payments.max-concurrent-in-transit`), out of ten connections. `InTransitGate` counts them. A request enters before it takes a connection and waits at most 2 s for a place. Payments to other banks, banks' status reports, refunds and operator resolutions pass through it.
- **Temporary problems get `503 temporarily-unavailable` with `Retry-After`**: a lock or statement timeout, a deadlock that outlived its retries, a lost or missing connection, or no place in the gate. The transaction was rolled back, or its fate is unknown because the connection broke while it committed. In both cases the same request with the same key is safe.
- **`409` now means only what it says**: the same key is being processed.

## Alternatives considered

- **Only the time limits.** Tried first. `LockContentionTest` holds the in-transit row and sends thirty payments to another bank. With the limits alone, a payment between two customers still got `503`, because the waiting payments held all ten connections and more were queued behind them.
- **A larger pool.** It moves the number at which the same thing happens, and PostgreSQL pays for each connection.
- **A second pool for payments in transit.** The same separation, with more connections and a second transaction manager to choose correctly everywhere.
- **Split the in-transit account.** It raises throughput ([load testing](../design/load-testing.md)), but a lock on one part would still take connections. It remains a separate decision.
- **`NOWAIT`.** Ordinary queues for the row last milliseconds. Refusing at once would turn normal load into errors.

## Consequences

- While the in-transit row is locked, payments between Settle's own customers go through, and the health check answers.
- Six at a time costs a little throughput and shortens the slowest answers. With 30 clients paying another bank from different accounts, on a 4-core machine shared with the database, Settle accepted about 104 payments a second with six places and 112 without a limit. The slowest one percent took over 0.45 to 0.57 s instead of over 0.81 s.
- The waits add up. In the worst case a payment to another bank waits about 13 s: 2 s for a place, 5 s for a connection, and 2 s each for its key, the payer's row and the in-transit row. Retrying a deadlock adds to that.
- A repeated request goes through the gate too, although it only reads the stored answer. While the row is locked it can get `503` for a payment that was made. Repeating it later returns the answer.
- `--check-invariants` has the same 30 s limit for a statement. A very large ledger needs a higher `SETTLE_DB_STATEMENT_TIMEOUT` for it.
- Under more load than the row can carry, payments to other banks are turned away after about 2 s instead of waiting longer. Clients must retry with the same key.
- Settling a cycle waits for the in-transit row for at most 2 s, then fails and runs again at the next interval.
- The number belongs to one process. Several instances of Settle would each let six in, and each has its own pool.
- **Not covered: one customer's row.** While it is locked, a payment from that customer to another bank can hold the in-transit row and wait, and all other payments to banks wait with it. About ten simultaneous payments from or to that customer hold every connection. With 30 clients paying from it, other payments took over 4 s or got `503`, and so did the health check and the outbox relay.
- **Not covered: a database that stops answering.** PostgreSQL enforces the limits, so they do not help if the server freezes or the network silently drops its answers. The driver then waits without end.

Both are in [Known gaps](../testing/known-gaps.md), with proposed fixes.
