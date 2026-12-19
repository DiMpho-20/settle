# ADR-0002: Modular monolith with separate simulator processes

- **Status:** Proposed
- **Date:** 2026-12-19

## Context

Settle's subject is correctness under failure *between* systems. Payment state changes, ledger postings and outgoing messages must commit together. Splitting Settle's own modules into services would turn local transactions into distributed ones, adding exactly the problems the project studies without a requirement to justify them. On the other hand, failures between Settle and the banks it talks to must be real network failures, not simulated method calls.

## Decision

- **Settle core** is one deployable with internal modules: `ledger`, `payments`, `switch`, `settlement`, `reconciliation`, plus background workers. Module boundaries are enforced by architecture tests.
- **Simulated participant banks** are separate processes with their own state, reachable only over HTTP.
- Settle plays two roles in one deployable: the **home institution** holding customer accounts, and the **switch** routing to other participants. In reality these are different organisations; they are kept as separate modules with separate ledger accounts so the simplification is visible and reversible.
- Workers coordinate only through PostgreSQL, so they can later run as a separate process from the same codebase.

## Alternatives considered

- **Microservices per module** (ledger, payments, switch as services): rejected; adds distributed transactions and operational load without a requirement.
- **Simulators in-process**: rejected; would not exercise real timeouts, connection drops, crashes or partitions.
- **Separate switch-operator deployable**: deferred; possible later if modelling the switch as an independent institution adds learning value.

## Consequences

- Simple local transactions for the core; one database.
- Real network boundaries where failure matters.
- Docker Compose is needed to run the full system.
