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
6. Write the correctness rules down as an [invariants specification](../architecture/invariants.md) and back every rule with tests that a naive implementation fails.
7. Make failures observable and every payment traceable end to end.

## Scope

**In scope**

- One institution's customer ledger ("the home institution") plus a payment switch that routes to simulated external banks.
- On-us transfers (both customers in Settle) and off-us payments (beneficiary at a simulated bank).
- Inbound payments from simulated banks.
- Simulated banks that can time out, delay, duplicate, reorder, reject or crash, configured per scenario.
- Fault injection inside Settle itself (crash between steps, lost database connections).
- End-of-day cut-off, net settlement positions and reconciliation against simulated statements.
- A single currency (ZAR) at first, with currency enforced on every account.

**Out of scope (for now)**

- Real money, real banks or real customer data.
- Full ISO 8583 or ISO 20022 compliance. Settle uses recognisably structured subsets.
- Card schemes, authorisation holds for cards, chargebacks.
- Foreign exchange (a later extension).
- User interfaces beyond an eventual minimal operator console.
- Authentication beyond what is needed to make the API realistic.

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
