# Technical tour

Settle on one page: what it is, how a payment moves, and which decisions matter. Everything is simulated.

## The question behind it

A bank sends a payment to another bank and gets no answer. Refunding the customer may pay the money twice. Doing nothing may lose it. Settle treats "no answer" as a state of its own and moves money only on evidence.

## One payment, step by step

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Settle
    participant B as Simulated bank
    C->>S: POST /payments with an idempotency key
    Note over S: one transaction: ledger entry, state, message to send
    S-->>C: 202 Accepted
    S->>B: instruction, same id on every retry
    B--xS: the answer stops halfway
    Note over S: UNKNOWN. The money stays in transit
    S->>B: what happened to it?
    B-->>S: it is paid
    Note over S: CLEARED, with a second ledger entry
    Note over S,B: after the cut-off: one entry pays the bank, then its statement is compared
```

| Step | Debit | Credit |
|---|---|---|
| Accepted | Customer | Payments in transit |
| Cleared, on evidence that the bank paid | Payments in transit | Owed to the bank |
| Or reversed, on evidence that it did not and cannot any more | Payments in transit | Customer |
| Settled, once per day and for all payments together | Owed to the bank | Settlement account |

The other direction is shorter. A bank sends a payment for one of Settle's customers, and Settle decides it in one transaction: credited, or turned away with a reason. If the bank gets no answer it sends the same message again, and once the message has expired it asks. Settlement then moves only the difference between the two directions ([incoming payments](design/incoming-payments.md)).

## Seven decisions

1. **The database enforces the accounting.** PostgreSQL refuses an unbalanced entry, an edit to history and a payment that is both cleared and reversed, whatever the application does. [ADR-0005](adr/0005-append-only-double-entry-ledger.md)
2. **Row locks in a fixed order** protect balances. This was chosen after measuring four alternatives on one busy account. [ADR-0008](adr/0008-concurrency-control-policy.md)
3. **An outbox in PostgreSQL instead of a message broker.** The message commits together with the money, so a crash cannot separate them. [ADR-0006](adr/0006-postgres-outbox-no-broker.md)
4. **Instructions expire.** "Never received" is only a safe reason for a refund when the instruction can no longer arrive. [ADR-0009](adr/0009-refund-only-on-evidence.md)
5. **A payment joins its settlement cycle when it clears,** under a lock that settlement waits for, so no payment falls between two days. [ADR-0011](adr/0011-payments-join-their-settlement-cycle-when-they-clear.md)
6. **Every wait has an end.** One deadline covers a whole call to a bank, including the body, and every wait for the database is bounded. [ADR-0013](adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md), [ADR-0014](adr/0014-every-wait-for-the-database-is-bounded.md)

7. **An incoming payment is decided at once.** The credit and the answer commit together, so a repeated message finds its answer. Nothing is credited after its expiry, so "never received" is a promise the other bank can rely on. [ADR-0018](adr/0018-incoming-payments-decided-at-once.md)

## Defects worth knowing

An audit of the finished system found that a bank could stop all of Settle's background work by sending the headers of an answer and then nothing more. The HTTP client's timeout covered only the headers, and all jobs shared one thread. Retries, enquiries and settlement stood still while the health check said `UP`.

The fix is a deadline for the whole exchange, a scheduler for each job, and a health check that notices a job that does not end. Tests hold connections open halfway to keep it fixed, and the failure lab shows it as "Stop halfway".

A second one appeared when the chaos runs began to send payments in both directions. Thousands of requests while the database was away used up Settle's memory, and the process stayed broken after the database was back. Settle now limits the connections it holds, and a test floods it with 6,000 senders.

## How it is tested

- Rules are written down first, as [24 invariants](architecture/invariants.md). A checker runs them after every integration test, after every chaos run and on demand.
- Tests use a real PostgreSQL. Where it matters, they start both applications and compare both banks' books.
- Random tests print their seed, so a failure can be repeated.

The [testing strategy](testing/strategy.md) maps every rule to its tests.

## Where to look in the code

| To see | Open |
|---|---|
| The accounting rules in SQL | `db/migration/V3__ledger_integrity.sql`, `V15__closed_entries_and_one_outcome.sql` |
| Posting under locks | `ledger/Ledger.java` |
| What happens on silence | `payments/PaymentResolver.java` |
| Sending after a crash | `outbox/Outbox.java`, `payments/InstructionRelay.java` |
| Deciding an incoming payment | `incoming/ReceiveInstruction.java` |
| How a bank should send | `PaymentSender.java` in the simulator |
| Settling with the central bank | `settlement/Settlement.java` |
| Matching a statement | `reconciliation/StatementMatcher.java` |
| Every way a bank can fail | `FailureScenariosTest.java` |

## What it is not

It is not ready for production and has never handled real money. [Known gaps](testing/known-gaps.md) lists the open weaknesses.
