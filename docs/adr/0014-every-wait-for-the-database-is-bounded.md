# ADR-0014: Waits for the database are bounded, and one locked account cannot use every connection

- **Status:** Proposed
- **Date:** 2026-12-27
- **Implementation:** complete and covered by tests, see [Verification](#verification)

## Context

Only the wait for an idempotency key had a limit. Every other wait for a row lock was endless, and a request waited 30 seconds for a free connection. All payments to other banks, and all their clearings and refunds, lock the balance row of one in-transit account per currency. If something held that row, such as a forgotten transaction in a database tool, each of them took a connection and waited. With ten waiting, nothing else in Settle could use the database, although a payment between two of Settle's own customers never needs that row.

There were two further faults. A lock wait inside a payment was reported as `409 idempotency-request-in-progress`, which was untrue. All other temporary problems were reported as `500 internal-error`, which tells a client that trying again is pointless.

## Decision

- **Every connection of the pool has limits**, set when it connects and enforced by PostgreSQL: `lock_timeout` 2 s, `statement_timeout` 30 s and `idle_in_transaction_session_timeout` 30 s. Waiting for a free connection ends after 5 s. Flyway uses its own connection without these limits, because a migration may rightly take longer. Neither does a database tool, so a person can still hold a lock for as long as they like. The limits protect whoever waits for it.
- **The driver stops waiting after 35 s without any answer** (`socketTimeout`). PostgreSQL cannot enforce its limits when its machine freezes or the network drops its answers. The driver's limit is longer than the statement timeout, so it never ends a statement that PostgreSQL would still allow.
- **At most six transactions work on money in transit at once** (`settle.payments.max-concurrent-in-transit`), out of ten connections. `InTransitGate` counts them. A request enters before it takes a connection and waits at most 2 s for a place. Payments to other banks, banks' status reports, refunds and operator resolutions pass through it.
- **At most three payments from or to one customer account are in progress at once** (`settle.payments.max-concurrent-per-account`). `AccountGate` counts them, before `InTransitGate` and with the same wait of 2 s. They take turns at the account's row anyway. Refunds to one account have the same limit, counted apart from its payments: a refund can wait for money in transit, and the customer's payments to other customers must not wait with it.
- **A payment to another bank, or a refund, first waits until the customer's row is free, for at most 0.5 s and without keeping it.** The wait is short because it occupies one of the six places. Then it locks both rows in the usual order ([ADR-0008](0008-concurrency-control-policy.md)). The in-transit account is older than most customer accounts, so its row comes first in that order. Without the extra step, one payment that waits for its payer keeps the in-transit row for up to 2 s and holds up all payments to other banks.
- **Temporary problems get `503 temporarily-unavailable` with `Retry-After`**: a lock or statement timeout, a deadlock that outlived its retries, a lost or missing connection, or no place in the gate. The transaction was rolled back, or its fate is unknown because the connection broke while it committed. In both cases the same request with the same key is safe.
- **`409` now means only what it says**: the same key is being processed.

## Alternatives considered

- **Only the time limits.** Tried first. `LockContentionTest` holds the in-transit row and sends thirty payments to another bank. With the limits alone, a payment between two customers still got `503`, because the waiting payments held all ten connections and more were queued behind them.
- **A larger pool.** It moves the number at which the same thing happens, and PostgreSQL pays for each connection.
- **A second pool for payments in transit.** The same separation, with more connections and a second transaction manager to choose correctly everywhere.
- **Split the in-transit account.** It raises throughput ([load testing](../design/load-testing.md)), but a lock on one part would still take connections. It remains a separate decision.
- **Lock the in-transit row last.** It needs no extra step, but moves the problem: a refund that waits for the in-transit row then holds the customer's row, and that customer's other payments wait. `LockContentionTest` failed with it.
- **`NOWAIT`.** Ordinary queues for the row last milliseconds. Refusing at once would turn normal load into errors.

## Consequences

- While the in-transit row is locked, payments between Settle's own customers go through, and the health check answers.
- Six at a time costs a little throughput and shortens the slowest answers. With 30 clients paying another bank from different accounts, on a 4-core machine shared with the database, Settle accepted about 104 payments a second with six places and 112 without a limit. The slowest one percent took over 0.45 to 0.57 s instead of over 0.81 s.
- The waits add up. In the worst case a payment to another bank waits about 15.5 s: 2 s for each of the two gates, 5 s for a connection, 2 s for its key, 0.5 s for the payer's row to be free, and 2 s each for the in-transit row and the payer's. Retrying a deadlock adds to that.
- A repeated request goes through the gates too, although it only reads the stored answer. While a row is locked it can get `503` for a payment that was made. Repeating it later returns the answer.
- `--check-invariants` has the same 30 s limit for a statement. A very large ledger needs a higher `SETTLE_DB_STATEMENT_TIMEOUT` for it, and then a higher `SETTLE_DB_SOCKET_TIMEOUT` too.
- Under more load than the row can carry, payments to other banks are turned away after about 2 s instead of waiting longer. Clients must retry with the same key.
- Settling a cycle waits for the in-transit row for at most 2 s, then fails and runs again at the next interval.
- The numbers belong to one process. Several instances of Settle would each let as many in, and each has its own pool.
- While a customer's row is locked, other customers' payments go through. Payments that share an account with the waiting ones, such as the same payee, still wait up to 2 s.
- The gate for each account and the extra step cost nothing that could be measured. With 30 clients on the same 4-core machine, the results before and after overlapped: 176 to 190 and 158 to 215 payments a second into one account, 133 to 160 and 137 to 175 to another bank. The slowest one percent into one account took over 0.21 to 0.28 s instead of over 0.55 to 0.73 s.
- If the database freezes, requests that already use a connection get `503` after 35 s, and new ones after 5 s. The pool recovers by itself.
- The measurements above were made before 2026-12-28, when refunds got a limit for each customer and the wait for a customer's row was cut from 2 s to 0.5 s. A comparison after that change found no difference: 107 and 108 payments a second to another bank before it, 106 and 113 after it, with 32 clients on a 4-core machine that also ran the database, the simulated bank and k6.
- **Not covered: many locked customers at once.** The limits are for each customer. About eight or more locked at the same moment can still fill `InTransitGate` for a short time ([known gaps](../testing/known-gaps.md#many-locked-customers-at-once)).

## Verification

| Part of the decision | Test |
|---|---|
| The limits are in force on the pool's connections, and Flyway's connection has none | `ConnectionLimitsTest` |
| PostgreSQL ends a lock wait and a long statement | `TemporaryFailureResponseTest`, `LockContentionTest` |
| A silent database is given up on, and the pool recovers | `FrozenDatabaseTest` |
| Six places in transit and three for each account, given back after every outcome | `InTransitGateTest`, `AccountGateTest` |
| A locked in-transit row leaves other payments alone | `LockContentionTest` |
| A locked customer holds up only their own payments, also with many refunds | `LockContentionTest` |
| `503` with `Retry-After` for temporary problems, `409` only for a key in progress | `TemporaryFailureResponseTest`, `LockContentionTest`, `IdempotencyApiTest` |
