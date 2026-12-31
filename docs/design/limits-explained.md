# Limits explained

Why Settle's time, size and capacity limits look the way they do, how they depend on each other, and where to look when one of them is hit. The decisions are recorded in [ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md) and [ADR-0014](../adr/0014-every-wait-for-the-database-is-bounded.md).

## The idea behind all of them

Every wait ends, every answer has a largest size, and no single customer, bank or job can use up something that the others need. When a limit is hit, Settle gives up the *work*, never the *truth*: a transaction is rolled back whole, or an outcome stays unknown and is asked for again. No limit ever leads to a refund.

## A call to a bank

```mermaid
flowchart LR
    A[Send] --> B{All of it here<br/>within 2 s?}
    B -- no --> T[TIMEOUT]
    B -- yes --> C{Within the<br/>size limit?}
    C -- no --> L[TOO_LARGE]
    C -- yes --> D{Readable?}
    D -- no --> U[Unusable answer]
    D -- yes --> E[Evidence]
    T --> F[Outcome unknown, ask again]
    L --> F
    U --> F
```

- **Why the status of a failed answer is thrown away.** A `404` can mean "never received", which allows a refund once the instruction has expired. Half an answer must not count as that. So the code that reads evidence never sees a status that came with an incomplete or oversized answer.
- **Why Settle has a deadline of its own.** The timeout of Java's HTTP client ends when the headers arrive. `ParticipantClient` waits for the complete answer and cancels the call at the deadline, which closes the connection.
- **Why Settle has its own size limit too.** Java 25 has `BodyHandlers.limiting`, but it fails with a general error that only its text tells apart from a broken connection. `LimitedBody` fails with an exception of its own, so operators see the true reason. It counts bytes as they arrive and does not trust `Content-Length`.
- **Why a large statement is refused and not cut.** The part that was read could look like a complete, smaller statement. Payments in the missing part would then be reported as not booked.

## A payment to another bank

It passes these in order, and so does a payment from another bank, whose shared row is what that bank owes. The order matters more than the numbers.

| Step | Limit | Protects |
|---|---|---|
| 1. `AccountGate` | 3 per customer, wait 2 s | Everyone from one busy or locked customer |
| 2. `InTransitGate` | 6 in total, wait 2 s | The 4 remaining connections, for everything that does not touch money in transit |
| 3. Connection pool | 10, wait 5 s | PostgreSQL |
| 4. Wait for the customer's row without keeping it | 0.5 s | The in-transit row from being held by someone who waits |
| 5. Lock both rows in ascending order | 2 s each | Against deadlocks |

- **Why the customer comes first.** If a payment took one of the six places and then waited for its customer, six payments of one customer would stop all other banks' payments.
- **Why both gates come before the connection.** Waiting for a place then costs a virtual thread, not a connection.
- **Why refunds are counted apart from payments.** Refunds may wait for money in transit. In the first version they shared the customer's three places, and that customer's payments to other customers then waited for something they do not need. `LockContentionTest` found it.
- **Why step 4 exists.** The in-transit account is older than most customers, so its row is locked first. Without step 4, one payment waiting for its customer would hold the row that every payment to another bank needs. Step 4 locks the customer's row inside a savepoint and rolls back to it, which releases the lock.
- **Why step 4 has a shorter limit.** While it waits, it occupies one of six places. Someone who waits longer than half a second for a customer's row is not in an ordinary queue, which takes milliseconds.
- **Why not simply more connections.** Ten waiting payments would become twenty. The same thing would happen a little later.

A gate gives its place back in a `finally` block, so an error or an interruption cannot lose one. The semaphores are fair: whoever waits longest goes first.

## Many requests at once

Every open connection to Settle costs memory for its buffers and its request, also while it only waits for a turn. Without a limit, a caller that keeps sending while the database is away can use up the heap. Java then fails in places that do not recover, and the process stays broken after the database is back.

So Settle holds at most 1,000 connections (`SETTLE_MAX_CONNECTIONS`). Further ones wait in the operating system's queue, where they cost Settle nothing, and are then turned away. The number suits a heap of 384 MB, which is what Settle gets on an instance with 512 MB. `FloodTest` runs 6,000 senders against a Settle without a database: before the limit it ended with `OutOfMemoryError` and never answered again.

The gates below the connections stay the first line of defence. This limit only makes sure that there is always a process left to say `503`.

## Background jobs

Each job has one thread of its own. That gives two properties at once: a job never overlaps itself, and it cannot delay another. Nothing stops a run that takes long. Settling a large cycle may rightly take long, and an interrupted run would only start again.

A new job needs a scheduler bean in `BackgroundJobs` and `@Scheduled(scheduler = ...)`. `ArchitectureTest` fails without it.

## How the numbers depend on each other

| If you change | Keep |
|---|---|
| `settle.switch.request-timeout` (2 s) | Shorter than `settle.outbox.claim-lease` (5 s) and at most `settle.resolution.clock-skew-margin` (5 s), or an instruction could be sent twice at once, or a refund decided too early |
| `settle.switch.max-statement-size` (10 MB) | Small enough to arrive within the request timeout, and to be held in memory twice, as text and as objects |
| `SETTLE_MAX_CONNECTIONS` (1000) | In proportion to the heap. Twice as many need about twice the memory |
| `settle.payments.max-concurrent-in-transit` (6) | Well below the pool size (10) |
| `SETTLE_DB_STATEMENT_TIMEOUT` (30 s) | Below `SETTLE_DB_SOCKET_TIMEOUT` (35 s), or the driver breaks connections that PostgreSQL would still answer |

## When something is stuck

| You see | It means | Look at |
|---|---|---|
| `503 temporarily-unavailable` for one customer | Something holds that customer's row | `SELECT pid, state, query, xact_start FROM pg_stat_activity WHERE state <> 'idle' ORDER BY xact_start` |
| `503` for all payments to other banks, while those between customers work | Something holds the in-transit row | The same |
| `503` for everything | The pool is empty, or the database is gone | `hikaricp_connections_pending`, `/actuator/health` |
| `409 idempotency-request-in-progress` | The same key is being processed right now | Repeat with the same key |
| `TIMEOUT` or `TOO_LARGE` in a payment's history | The bank's answer was not used | The payment stays open. `settle_participant_call_seconds{bank}` shows whether it is one bank |
| A bank under "Bank statements Settle cannot use" | Its statement was refused | The reason and the beginning of the answer, on the desk |
| `/actuator/health/jobs` answers `503` | A job's run takes longer than 30 s | `settle_job_running_seconds{job}`, then a thread dump: the threads are named after the jobs |

## Where to read

| Rule | Code | Test |
|---|---|---|
| Deadline and size | `ParticipantClient`, `LimitedBody` | `OffUsRoutingTest`, `AnswerSizeTest`, `StalledBankTest` |
| Gates | `AccountGate`, `InTransitGate` | `AccountGateTest`, `InTransitGateTest`, `LockContentionTest` |
| Waiting without keeping | `Ledger.awaitUnlocked` | `LockContentionTest` |
| Limits of a connection | `application.yaml` | `ConnectionLimitsTest`, `FrozenDatabaseTest` |
| `503` or `409` | `ApiExceptionHandler` | `TemporaryFailureResponseTest` |
| Connections | `application.yaml` | `FloodTest` |
| Jobs | `BackgroundJobs` | `BackgroundJobsTest`, `ArchitectureTest` |
| Refused statements | `Reconciliation` | `ReconciliationTest` |
| Old keys | `IdempotencyService`, `PaymentController` | `IdempotencyApiTest` |
