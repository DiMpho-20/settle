# Settle

**A payment ledger and switch simulator that moves money exactly once, even when networks, participants and its own processes fail.**

> **Simulator notice.** Settle does not connect to real banks or process real money. All participants, customers and transactions are simulated with synthetic data. Message formats are *simplified subsets inspired by* ISO 20022 and make no claim of compliance.

## The problem

Payment systems move money between institutions over unreliable networks. Messages time out, get duplicated or arrive out of order. Processes crash halfway through a transaction. A request that "failed" may in fact have succeeded. A naive `UPDATE accounts SET balance = balance - x` design loses or duplicates money as soon as any of this happens.

Settle shows how a payment platform stays correct anyway, using double-entry accounting, idempotency, a transactional outbox, explicit reversals, settlement and reconciliation.

## The guarantees

> No money is created, lost or moved twice, and every balance can be proven from an immutable history, under concurrency and injected failure.

Each guarantee is written down in [`docs/INVARIANTS.md`](docs/INVARIANTS.md) and is (or will be) enforced by automated tests that a naive implementation fails.

| Guarantee | Mechanism |
|---|---|
| Every ledger transaction balances | Double-entry postings, database-enforced zero-sum constraint |
| History is never rewritten | Append-only ledger; corrections are reversing entries |
| Retries never duplicate money | Idempotency keys with request fingerprints; unique constraints on financial effects |
| Concurrency never corrupts balances | Explicit row locking with a fixed lock order; serialization-failure retries |
| Nothing committed is silently lost | Transactional outbox; at-least-once delivery with consumer deduplication |
| A timeout is never assumed to be a failure | `UNKNOWN` state, status enquiry before any reversal |
| Settlement is safe to rerun | Deterministic cycles keyed by cut-off; one settlement entry per cycle |

## Architecture at a glance

```mermaid
flowchart LR
    Client[API client] -->|HTTPS + Idempotency-Key| API
    subgraph Settle["Settle core (one deployable, modular)"]
        API[Payments API] --> Payments[Payments module]
        Payments --> Ledger[Ledger module]
        Payments --> Outbox[(Outbox)]
        Relay[Outbox relay worker] --> Switch[Switch module]
        Settlement[Settlement & reconciliation]
    end
    Ledger --> DB[(PostgreSQL)]
    Outbox --> DB
    Switch -->|pacs.008-like| BankA[Simulated bank A]
    Switch -->|pacs.008-like| BankB[Simulated bank B]
    BankA -->|pacs.002-like callbacks| API
    BankB -->|pacs.002-like callbacks| API
```

Simulated banks run as **separate processes** because failure between processes is the subject of the project. Inside Settle, a single modular application keeps transactions simple until a real requirement justifies splitting it. See [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md).

## Why these decisions

- **PostgreSQL as the system of record**, leaning on transactions and constraints rather than application checks alone ([ADR-0004](docs/adr/0004-postgresql-system-of-record.md)).
- **A modular monolith plus separate simulator processes**, not microservices ([ADR-0002](docs/adr/0002-modular-monolith-with-separate-simulators.md)).
- **A Postgres-backed outbox and work queue**, not Kafka ([ADR-0006](docs/adr/0006-postgres-outbox-no-broker.md)).
- **An append-only ledger with integer minor units** ([ADR-0005](docs/adr/0005-append-only-double-entry-ledger.md)).
- **Java and Spring Boot with explicit SQL**, for precise control over transactions and locking ([ADR-0003](docs/adr/0003-backend-language-and-framework.md), [ADR-0007](docs/adr/0007-explicit-sql-over-orm.md)).

## Evidence

Nothing has been measured yet. This section will hold the invariant test results, chaos run summaries (with seeds) and load test numbers (with the hardware they ran on) as each phase lands.

## Status

**Phase 0, foundation.** Documentation, architecture and technology decisions are in review. No application code exists yet. See the [roadmap](docs/ROADMAP.md).

## Documentation

| Document | Contents |
|---|---|
| [Project overview](docs/PROJECT_OVERVIEW.md) | Problem, objectives, scope, intended users |
| [Architecture](docs/ARCHITECTURE.md) | Components, responsibilities, payment flow |
| [Domain model](docs/DOMAIN_MODEL.md) | Financial and payment concepts, entity relationships, state machine |
| [Invariants](docs/INVARIANTS.md) | The correctness specification |
| [Testing strategy](docs/TESTING_STRATEGY.md) | Test layers, failure scenarios, chaos methodology |
| [Tech stack](docs/TECH_STACK.md) | Selected technologies and trade-offs |
| [Roadmap](docs/ROADMAP.md) | Phased milestones |
| [ADRs](docs/adr/) | Architecture decision records |

## Getting started

There is nothing to run yet. From Phase 1 onwards the project will start with:

```bash
docker compose up        # PostgreSQL, Settle core, simulated banks
./mvnw verify            # unit, integration and concurrency tests (needs Docker)
```

Prerequisites will be Docker and a JDK (version per ADR-0003).
