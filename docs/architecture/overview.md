# Architecture

This document describes the components of Settle, what each is responsible for and how a payment flows through them. Entity definitions live in [the domain model](domain-model.md); technology choices live in [the technology stack](tech-stack.md).

## Guiding principles

1. **The database is the source of truth.** Every state change that matters is a PostgreSQL transaction. Correctness rules are enforced by constraints wherever possible, not only by application code.
2. **One transaction per business step.** A step changes payment state, writes ledger postings and enqueues outgoing messages *atomically*. There are no distributed transactions.
3. **Delivery is at least once, effects are exactly once.** Every message can arrive twice; every consumer deduplicates.
4. **Ambiguity is a state, not an error.** A timeout moves a payment to `UNKNOWN`, never to `FAILED`.
5. **Boundaries before processes.** Modules have clear interfaces inside one deployable. A module becomes its own process only when a requirement demands it.

## System context

```mermaid
flowchart TB
    Client[API client / load generator]
    Operator[Operator]
    subgraph SettleCore["Settle core (single deployable)"]
        direction TB
        API[HTTP API<br/>payments, inbound callbacks, ops]
        Payments[Payments<br/>lifecycle + state machine]
        Incoming[Incoming<br/>payments from other banks]
        Ledger[Ledger<br/>accounts, journal, postings]
        Switch[Switch<br/>routing, participant adapters]
        Settlement[Settlement<br/>cut-off, net positions]
        Recon[Reconciliation<br/>statement matching]
        Workers[Workers<br/>outbox relay, timeout sweeper,<br/>settlement scheduler]
        Checker[Invariant checker]
    end
    DB[(PostgreSQL)]
    Sim[Simulated banks<br/>one process each]

    Client --> API
    Operator --> API
    API --> Payments
    API --> Incoming
    Payments --> Ledger
    Incoming --> Ledger
    Payments --> Switch
    Settlement --> Ledger
    Settlement --> Payments
    Settlement --> Incoming
    Recon --> Payments
    Recon --> Settlement
    Recon -- "asks for statements" --> Switch
    Workers --> Payments
    Workers --> Switch
    Workers --> Settlement
    SettleCore --> DB
    Checker -.reads.-> DB
    Switch -- "instruction / enquiry / statement request (HTTP)" --> Sim
    Sim -- "status reports, payments to Settle's customers (HTTP)" --> API
```

Docker Compose runs two banks. The switch routes by bank code, so further ones are a matter of configuration ([ADR-0017](../adr/0017-several-banks-by-configuration.md)).

## Components

| Component | Responsibility | Does **not** |
|---|---|---|
| **HTTP API** | Validates requests, enforces idempotency keys, exposes payment status, receives participant callbacks, exposes operator endpoints | Contain business rules |
| **Payments** | Owns the payment lifecycle and its state machine; decides which ledger entries to post at each transition | Compute balances or talk to participants directly |
| **Incoming** | Receives payments from other banks: decides each once, credits the customer and stores the answer in one transaction ([design](../design/incoming-payments.md)) | Send anything. The sending bank asks |
| **Ledger** | Owns accounts, journal entries and postings; enforces balance, currency and overdraft rules; exposes balances | Know what a "payment" is (it records entries with a reference) |
| **Switch** | Chooses the destination participant, builds instructions, sends them, handles enquiries and maps participant responses | Write ledger entries |
| **Settlement** | Decides which cycle a payment clears in, closes a cycle after its cut-off, asks the central bank to move the net positions, and after its confirmation posts one entry and moves the payments to `SETTLED` ([design](../design/settlement.md)) | Change what a payment did |
| **Reconciliation** | Matches participant statements against Settle's records, explains each match, queues exceptions ([design](../design/settlement.md#matching)) | Auto-correct the ledger (corrections are explicit, audited entries) |
| **Central bank** (simulated) | Carries out each settlement request once and confirms it, in tables and transactions of its own ([ADR-0023](../adr/0023-settled-when-the-central-bank-says-so.md)) | Know anything of Settle's payments |
| **Workers** | Background loops that claim work from PostgreSQL (`FOR UPDATE SKIP LOCKED`): outbox relay, timeout and enquiry sweeper, settlement scheduler | Hold state in memory that is not also in the database |
| **Invariant checker** | Runs the SQL checks in [the invariants specification](invariants.md) against any database, live or after tests | Modify data |
| **Console** | Read-only views for the [operator console](../design/operator-console.md), whose pages Settle serves itself | Change anything, or decide what is safe |
| **Simulated banks** | Separate processes that hold their own small ledger of beneficiary accounts, respond to instructions and enquiries, send payments of their own customers, emit statements, and misbehave on command (delay, duplicate, reorder, reject, time out, crash) | Share Settle's database |

Workers run inside every Settle process. They only coordinate through PostgreSQL, so [several instances](#several-instances) share the work.

### Module boundaries

```mermaid
flowchart LR
    api --> payments
    api --> ops
    api --> console[console: read-only views]
    api --> incoming
    incoming --> payments
    incoming --> ledger
    settlement --> incoming
    payments --> ledger
    payments --> switch_api[switch: API]
    payments --> outbox
    settlement --> payments
    settlement --> ledger
    reconciliation --> settlement
    reconciliation --> payments
    reconciliation --> switch_api
```

Rules. `ArchitectureTest` checks on every build which packages may use which. That no module reads another's tables is checked in review, because the test cannot see inside SQL:

- `ledger` depends on nothing else in Settle.
- Only `payments`, `incoming` and `settlement` may write ledger entries, and only through the ledger's public interface.
- `switch` never touches ledger tables.
- `outbox` stores and hands out events and knows nothing about payments or banks. The relay that acts on them lives in `payments`, because the result of a send is a payment transition.
- `payments` does not know `settlement`. It declares what it needs when a payment clears (`ClearingCycles`), and `settlement` implements it.
- `reconciliation` never uses the ledger. It can report a difference, not correct one.
- `jobs` gives each background job a scheduler of its own and knows the jobs only by name ([ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md)).
- No module reads another module's tables directly. Three read-only exceptions exist: the invariant checker, `reconciliation`, which joins payments of both directions with statement lines, and `console`, whose views join payments with their deliveries and enquiries. Only the API uses `console` ([ADR-0010](../adr/0010-operator-console-as-static-pages.md)).

## Payment flow (off-us, happy path)

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant API as Settle API
    participant P as Payments
    participant L as Ledger
    participant O as Outbox
    participant R as Outbox relay
    participant S as Switch
    participant B as Simulated bank

    C->>API: POST /payments (Idempotency-Key)
    API->>API: Look up key, same key + same fingerprint → return stored response
    API->>P: Create payment
    Note over P,O: One DB transaction
    P->>L: Debit customer, credit in-transit (locks accounts in fixed order)
    P->>P: RECEIVED → ACCEPTED
    P->>O: Insert "send instruction" event
    API-->>C: 202 Accepted (payment id, status ACCEPTED)
    R->>O: Claim event (SKIP LOCKED)
    R->>S: Send instruction
    S->>B: pacs.008-like instruction (attempt n)
    B-->>S: 202 received
    R->>P: ACCEPTED → ROUTED, event delivered (one DB transaction)
    B->>API: pacs.002-like status report (ACCEPTED)
    API->>P: Apply report (deduplicated by message id)
    Note over P,L: One DB transaction
    P->>L: Debit in-transit, credit due-to-participant B
    P->>P: ROUTED → CLEARED
```

The client gets `202 Accepted` once the payment is durably accepted and funds are moved to in-transit. It never waits on the participant.

## Payment flow (from another bank)

One request, one transaction, one answer. The bank repeats the request until it has the answer, and asks once the instruction has expired. The sequence, and what happens in each failure, is in [Incoming payments](../design/incoming-payments.md#success).

## Failure handling

Each failure below has a defined response. The full list, with tests, is in [the testing strategy](../testing/strategy.md).

| Failure | What Settle does |
|---|---|
| Client retries the same request | Idempotency key returns the original response; no new payment or entry |
| Two concurrent requests with the same key | Unique constraint lets one win. The other waits up to 2 s for the stored response, and gets `409` with `Retry-After` if there is none by then |
| Process crashes after commit, before sending | Outbox row is still there; the relay sends it after restart ([design](../design/outbox.md)) |
| Process crashes before commit | Nothing happened; the client's retry creates the payment once |
| Participant times out, drops the connection or returns an error | Payment → `UNKNOWN`; the relay resends the same instruction until it expires, and the resolver sends status enquiries and acts only on evidence. Never reverse on timeout alone ([design](../design/failure-handling.md)) |
| Participant sends the same report twice | Inbound message id dedup; the second is acknowledged with no effect |
| Reports arrive out of order | State machine rejects illegal transitions; late reports for terminal payments are recorded and ignored, and flagged as conflicts if they contradict the outcome |
| A bank gets no answer for a payment it sent | It sends the same message again and gets the first decision; after the expiry it asks, and "never received" is final |
| Participant definitively rejects | Explicit reversal entry: debit in-transit, credit customer; payment → `REVERSED` |
| Serialization failure or deadlock | Transaction retried with bounded backoff; lock ordering minimises deadlocks |
| Something holds a lock for long, or the database is overloaded | Waits end after seconds with `503` and `Retry-After`. Payments in transit can use at most six of the ten connections, so the rest of Settle goes on ([ADR-0014](../adr/0014-every-wait-for-the-database-is-bounded.md)) |
| Message cannot be delivered after N attempts or before it expires | Event moves to dead letter; operator repair action is itself audited |

## Several instances

Any number of Settle processes can run on one database. They share nothing else and have no leader: each serves every request and runs every background job, and row locks, leases and unique indexes in PostgreSQL divide the work.

```mermaid
flowchart LR
    C[Clients, console, banks] --> G[Gateway]
    G --> A[Settle 1<br/>API + background jobs]
    G --> B[Settle 2<br/>API + background jobs]
    A --> DB[(PostgreSQL<br/>ledger, payments, outbox,<br/>idempotency keys, sessions)]
    B --> DB
```

What keeps two instances from doing the same thing twice, kind of work by kind of work, is in [ADR-0015](../adr/0015-several-instances-share-only-the-database.md). How to run it is in [Several instances](../operations/several-instances.md).

## Who may do what

| Caller | Proves it with | May |
|---|---|---|
| Operator | Password, then a session or HTTP Basic | Everything |
| Customer | Email and password | See and use their own account under `/me` ([ADR-0031](../adr/0031-customer-accounts.md)), and the console like a guest ([ADR-0032](../adr/0032-customers-look-around.md)) |
| Guest, if allowed | Nothing. It gets a session of its own | Read the console's pages, without names, and use demo accounts of their own ([who may do what](../operations/access.md)) |
| Bank | Its own token, or a shared one | Send payments and status reports in its own name, and ask about its payments |
| Anybody | Nothing | The health check and the sign-in page |

This holds where the login is switched on. Local runs have none and are reachable from the same computer only.

## Deployment view

Local and CI runs use Docker Compose:

```mermaid
flowchart LR
    subgraph compose[docker compose]
        pg[(postgres)]
        core[settle-core]
        a[sim-bank-a]
        b[sim-bank-b]
    end
    core --> pg
    core <--> a
    core <--> b
```

`compose.instances.yaml` adds a second instance and a gateway. A third file adds Prometheus, Grafana and Jaeger ([observability](../design/observability.md)). Chaos runs do not use Compose: they start the same applications as plain processes and put a proxy between them that can break connections ([chaos testing](../design/chaos-testing.md)).
