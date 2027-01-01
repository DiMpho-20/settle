# Project overview

## Problem

Moving money between institutions means coordinating separate systems over networks that drop, delay, duplicate and reorder messages. No participant can know for certain what another has done (the two generals problem). Real payment platforms cope by combining:

- a **double-entry ledger** that makes every financial movement balanced and auditable,
- **idempotency** so that retries are safe,
- **reliable messaging** so that committed work is never silently dropped,
- **explicit reversals** instead of edits to history, and
- **settlement and reconciliation** to prove that independent records agree.

Settle is a simulator that implements these techniques end to end and *proves* they work through automated tests, property-based tests and fault injection.

## Objectives

1. Model financial data correctly: balanced, immutable, integer-valued, currency-aware.
2. Keep balances correct under concurrent load on the same accounts.
3. Guarantee exactly-once **financial effects** over at-least-once **message delivery**.
4. Handle ambiguous outcomes (timeouts) without guessing, using status enquiry before reversal.
5. Settle and reconcile repeatably and explainably.
6. Write the correctness rules down as an [invariants specification](../architecture/invariants.md) and back every rule with tests that notice when it is broken.
7. Make failures observable and every payment traceable end to end.

## Scope

**In scope**

- One institution's customer ledger ("the home institution") plus a payment switch that routes to several simulated banks.
- On-us transfers (both customers in Settle) off-us payments (beneficiary at a simulated bank) and incoming payments (payer at a simulated bank).
- Simulated banks that can time out, delay, duplicate, reorder, reject or crash, configured per scenario.
- Fault injection inside Settle itself (crash between steps, lost database connections).
- End-of-day cut-off, net settlement positions and reconciliation against simulated statements.
- One currency per account and per entry. The demos use ZAR. Nothing converts between currencies.

**Out of scope (for now)**

- Real money, real banks or real customer data.
- Full ISO 8583 or ISO 20022 compliance. Settle uses recognisably structured subsets.
- Card schemes, authorisation holds for cards, chargebacks.
- Foreign exchange (a later extension).
- User interfaces beyond the operator console.
- Authentication beyond what is needed to make the API realistic.

## What is built

- A double-entry ledger with database-enforced invariants (balanced, single-currency, append-only entries; overdraft floors) and provable cached balances.
- Safe concurrent transfers on hot accounts using ordered row locks, with automatic retries of deadlocks and serialization failures.
- An idempotent payments API: retries never move money twice, including simultaneous duplicates.
- On-us payments complete in one transaction. Off-us payments follow a state machine (`ACCEPTED → ROUTED → CLEARED → SETTLED`, or `REVERSED` if the beneficiary bank rejects them). The switch sends each instruction with a stable message id and records every delivery attempt; status reports are applied exactly once.
- A transactional outbox: the instruction to send commits together with the payment. A relay delivers it at least once, retries with growing delays under the same message id, and keeps what it gives up on as dead letters.
- Payments whose outcome is unknown stay `UNKNOWN` until the beneficiary bank gives evidence. Settle asks with status enquiries and refunds only when the instruction was rejected or can no longer arrive.
- Incoming payments: a bank's instruction is decided once, credited at most once, and answered the same way every time. The bank can repeat it safely, and ask after it has expired.
- Several simulated banks, each its own service with its own secret, books and behaviour. On request, any of them loses, delays, duplicates, reorders, rejects or contradicts messages, crashes, or stops halfway through an answer.
- Operator endpoints for unresolved payments, dead letters and contradictory reports, with a few safe repair actions that record who did what and why.
- An operator console in the browser: a desk for payments that need a person, settlement cycles with both records of every difference, and a failure lab that breaks the simulated bank and compares both sides' books.
- Settlement cycles with a daily cut-off: one ledger entry settles the net amount with every bank, and settling again posts nothing.
- Reconciliation of each bank's own statement with Settle's payments, line by line with a reason, and an exception queue for a person to work through.
- An invariant checker that runs after every integration test and chaos run, and from the command line against any Settle database (`--check-invariants`).
- Seeded chaos runs that kill both processes and break the network while clients keep paying, on every push and every night.
- Correlation ids and OpenTelemetry traces that follow a payment through Settle and the bank, also after a crash, and [metrics with a dashboard](../design/observability.md) for what is stuck or needs a person.
- Load tests with k6 that check the books afterwards.

**Not built:** returning a credited payment, limits on what a bank may owe, and conversion between currencies. See [Known gaps](../testing/known-gaps.md).

## Simplification to be aware of

In reality the switch operator and the banks are different organisations with separate ledgers. Settle collapses the home institution and the switch into one deployable to keep the scope achievable, while keeping them as separate modules with separate ledger accounts. This is recorded in [ADR-0002](../adr/0002-modular-monolith-with-separate-simulators.md).

## Intended users

| User | What they get |
|---|---|
| Reviewers and interviewers | A readable specification, a clear architecture and evidence (test, chaos and load results) in one repository |
| Backend engineers | A worked reference for ledgers, idempotency, outbox, sagas and reconciliation in PostgreSQL |
| The author | A structured way to learn and defend payment-system correctness |

Within the simulation, the actors are **API clients** (initiating payments), **operators** (investigating stuck payments and reconciliation exceptions) and **simulated participant banks**.

## Relationship to ProcureTrace

ProcureTrace covers data engineering on real public data. Settle covers correctness under concurrency and failure on synthetic data. Both share one theme: systems you can trust and audit, built on immutable records and explainable decisions.
