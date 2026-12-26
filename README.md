# Settle

**A payment ledger and switch simulator that moves money exactly once, even when networks, participants and its own processes fail.**

> **Simulator notice.** Settle does not connect to real banks or process real money. All participants, customers and transactions are simulated with synthetic data. Message formats are *simplified subsets inspired by* ISO 20022 and make no claim of compliance.

## The problem

Payment systems move money between institutions over unreliable networks. Messages time out, get duplicated or arrive out of order. Processes crash halfway through a transaction. A request that "failed" may in fact have succeeded. A naive `UPDATE accounts SET balance = balance - x` design loses or duplicates money as soon as any of this happens.

Settle shows how a payment platform stays correct anyway, using double-entry accounting, idempotency, a transactional outbox, explicit reversals, settlement and reconciliation.

## The guarantees

> No money is created, lost or moved twice, and every balance can be proven from an immutable history, under concurrency and injected failure.

Each guarantee is written down in [`docs/architecture/invariants.md`](docs/architecture/invariants.md) and is enforced by automated tests that a naive implementation fails.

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
        Settlement[Settlement & reconciliation] --> Payments
    end
    Ledger --> DB[(PostgreSQL)]
    Outbox --> DB
    Switch -->|pacs.008-like| BankA[Simulated bank A]
    Switch -->|pacs.008-like| BankB[Simulated bank B]
    BankA -->|pacs.002-like callbacks| API
    Settlement -->|asks for camt.053-like statements| BankA
    BankB -->|pacs.002-like callbacks| API
```

Simulated banks run as **separate processes** because failure between processes is the subject of the project. Inside Settle, a single modular application keeps transactions simple until a real requirement justifies splitting it. See [`docs/architecture/overview.md`](docs/architecture/overview.md).

## Why these decisions

- **PostgreSQL as the system of record**, leaning on transactions and constraints rather than application checks alone ([ADR-0004](docs/adr/0004-postgresql-system-of-record.md)).
- **A modular monolith plus separate simulator processes**, not microservices ([ADR-0002](docs/adr/0002-modular-monolith-with-separate-simulators.md)).
- **A Postgres-backed outbox and work queue**, not Kafka ([ADR-0006](docs/adr/0006-postgres-outbox-no-broker.md)).
- **An append-only ledger with integer minor units** ([ADR-0005](docs/adr/0005-append-only-double-entry-ledger.md)).
- **Java and Spring Boot with explicit SQL**, for precise control over transactions and locking ([ADR-0003](docs/adr/0003-backend-language-and-framework.md), [ADR-0007](docs/adr/0007-explicit-sql-over-orm.md)).

## Evidence

- Every integration test ends with the invariant checker, and each ledger invariant has tests that bypass the application to prove the database enforces it ([invariant-to-test mapping](docs/testing/strategy.md#invariant-to-test-mapping)).
- A deliberately naive read-modify-write transfer runs through the same concurrency tests and is caught losing updates (L4) and overdrawing (L6); Settle passes them.
- [Concurrency experiment](docs/design/concurrency-experiments.md): on one hot account with 32 concurrent writers, ordered row locks completed all 800 transfers, while REPEATABLE READ, SERIALIZABLE and optimistic versioning stayed correct but gave up on over 80% after five retries.
- Twenty simultaneous requests with one Idempotency-Key create exactly one payment and one ledger entry.
- Off-us payments run end to end against a separate simulated bank over HTTP: accepted payments clear, rejected ones are reversed back to the payer, and a status report delivered ten times at once is applied once. After every test the checker confirms each payment's state matches its ledger entries (P1, P4).
- Settle is stopped between every two steps of sending an instruction and of applying a report. Each time nothing is lost and the money moves once (M1, M2, P1).
- Twelve failure scenarios run Settle against a misbehaving bank and compare both sides' books: lost instructions, lost answers, late arrivals, duplicate, reordered and contradictory reports, and a bank that crashes before or after crediting. Each payment ends in one correct outcome, and no timeout causes a refund (P5).
- [Chaos runs](docs/design/chaos-testing.md#results): in eight minutes of random faults, Settle was killed 50 times, the bank 55 times, and connections were cut, refused or slowed 198 times, while clients made 8,646 payments. Every payment ended once, every balance added up, and the bank had credited exactly what Settle cleared. Seeds are published so the runs can be repeated.
- [Settlement and reconciliation](docs/design/settlement.md): a payment cleared a nanosecond before the cut-off, or still committing when the cycle settles, lands in exactly one cycle. Eight settlers at once post one entry. Statements with missing, extra, repeated or altered lines raise exactly those exceptions and never touch the ledger. In four more chaos runs with a cut-off every three seconds, what Settle paid the bank equalled what the bank had credited, and all 673 differences caused by timing were explained by a later cycle.

- [Load tests](docs/design/load-testing.md): on a 4-core cloud machine shared with the database and the load generator, Settle completed 1,000 payments a second between its own accounts, and carried 156 a second to the other bank and back with the 99th percentile at 1.27 s, one second of which is the bank's. No payment failed, and every invariant held after 134,646 of them.

## Status

**Sprint 8: every payment can be followed end to end, and the limits are measured.** Working today:

- A double-entry ledger with database-enforced invariants (balanced, single-currency, append-only entries; overdraft floors) and provable cached balances.
- Safe concurrent transfers on hot accounts using ordered row locks, with automatic retries of deadlocks and serialization failures.
- An idempotent payments API: retries never move money twice, including simultaneous duplicates.
- On-us payments complete in one transaction. Off-us payments follow a state machine (`ACCEPTED → ROUTED → CLEARED → SETTLED`, or `REVERSED` if the beneficiary bank rejects them). The switch sends each instruction with a stable message id and records every delivery attempt; status reports are applied exactly once.
- A transactional outbox: the instruction to send commits together with the payment. A relay delivers it at least once, retries with growing delays under the same message id, and keeps what it gives up on as dead letters.
- Payments whose outcome is unknown stay `UNKNOWN` until the beneficiary bank gives evidence. Settle asks with status enquiries and refunds only when the instruction was rejected or can no longer arrive.
- A simulated participant bank that runs as its own service and loses, delays, duplicates, reorders, rejects, contradicts or crashes on request.
- Operator endpoints for unresolved payments, dead letters and contradictory reports, with a few safe repair actions that record who did what and why.
- An operator console in the browser: a desk for payments that need a person, and a failure lab that breaks the simulated bank and compares both sides' books.
- Settlement cycles with a daily cut-off: one ledger entry pays every bank its total, and settling again posts nothing.
- Reconciliation of each bank's own statement with Settle's payments, line by line with a reason, and an exception queue for a person to work through.
- An invariant checker that runs after every integration test and chaos run, and from the command line against any Settle database (`--check-invariants`).
- Seeded chaos runs that kill both processes and break the network while clients keep paying, on every push and every night.
- Correlation ids and OpenTelemetry traces that follow a payment through Settle and the bank, also after a crash, and [metrics with a dashboard](docs/design/observability.md) for what is stuck or needs a person.
- Load tests with k6 that check the books afterwards.

Not there yet: incoming payments from other banks, and settlement in the operator console. The operator login is off unless it is switched on, as the deployment does. See [the outbox design](docs/design/outbox.md#limits) and the [roadmap](docs/design/roadmap.md).

## Repository layout

```
settle-core/             Settle itself: ledger, payments, switch, outbox, API and operator console
participant-simulator/   a simulated bank, run as a separate application
settle-messages/         the messages the two exchange
scripts/                 demos and load tests to run against a running stack
load/                    the k6 load scenarios
monitoring/              Prometheus and Grafana configuration, with the dashboard
docs/                    documentation, one folder per subject (see below)
```

## Getting started

You need Docker. To build or test outside it, you also need JDK 25.

```bash
docker compose up --build    # PostgreSQL, Settle on http://localhost:8080, a simulated bank on :8090
./scripts/demo.sh            # once the log shows "Started SettleApplication"
./scripts/demo-failures.sh   # the bank loses messages and crashes; Settle works out what happened
./scripts/demo-settlement.sh # settles with the bank; needs short cycles, see docs/setup.md
```

Add `-f compose.yaml -f compose.observability.yaml` after `docker compose` for metrics, traces and a dashboard ([how](docs/design/observability.md#try-it)).

The operator console is at http://localhost:8080 and the interactive API docs at http://localhost:8080/swagger-ui.html. The first build can take several minutes.

[docs/setup.md](docs/setup.md) has the long version: ports, running from an IDE, every environment variable and a troubleshooting table.

## Testing

```bash
./mvnw verify    # unit, integration, concurrency and architecture tests; Docker must be running
```

Property tests print their seed, so a failure can be replayed with `-Dsettle.seed=<seed>`. See the [testing quickstart](docs/testing/quickstart.md) and the [strategy](docs/testing/strategy.md).

Chaos runs start with `./mvnw -pl settle-core -am test -Pchaos` ([options](docs/design/chaos-testing.md#a-chaos-run)).

## Deployment

Settle can run online on Render's free tier with an operator login in front of it: `render.yaml` describes the app, the token-protected simulated bank and PostgreSQL 18. See [docs/deployment.md](docs/deployment.md) for what the free tier means, what protects the public deployment, and the first-deployment steps.

## Documentation

Grouped by subject in `docs/`. [docs/index.md](docs/index.md) is the map of the whole set.

| Group | Contents |
|---|---|
| [docs/setup.md](docs/setup.md) | Running Settle locally, configuration and troubleshooting |
| [docs/deployment.md](docs/deployment.md) | Running Settle online on Render |
| [docs/architecture/](docs/architecture/) | Components and payment flow, domain model, invariants, technology stack |
| [docs/api/reference.md](docs/api/reference.md) | Every endpoint with its request, response and errors |
| [docs/testing/](docs/testing/) | Test strategy, invariant-to-test mapping and the quickstart |
| [docs/project/](docs/project/) | Problem and scope, and how the work is planned |
| [docs/design/](docs/design/) | Roadmap and the design note behind each phase |
| [docs/adr/](docs/adr/) | Architecture decision records |

To read it as a website: `pip install -r requirements.txt && mkdocs serve`, then open http://127.0.0.1:8000.

## Contributing

Run `./mvnw verify` before pushing. Commits follow Conventional Commits (`feat:`, `fix:`, `docs:`, `test:`, `refactor:`, `chore:`), one logical change each.
