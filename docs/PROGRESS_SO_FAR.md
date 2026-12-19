# Settle: progress so far (foundation to Sprint 3)

> Temporary study and review document, written 19 December 2026 after Sprint 3 merged. It pulls everything built so far into one place: what Settle is, why the stack was chosen, how the app works, and what each sprint delivered. The permanent docs (`README.md`, `docs/`, `docs/adr/`) remain the source of truth. Delete or archive this file once it has served its purpose.

## Contents

1. [What Settle is](#1-what-settle-is)
2. [The foundation (before any code)](#2-the-foundation-before-any-code)
3. [Why this stack](#3-why-this-stack)
4. [How the code is organised](#4-how-the-code-is-organised)
5. [How the app works](#5-how-the-app-works)
6. [Sprint 1: the ledger core](#6-sprint-1-the-ledger-core)
7. [Sprint 2: concurrency and the idempotent payments API](#7-sprint-2-concurrency-and-the-idempotent-payments-api)
8. [Sprint 3: off-us payments, the switch and a simulated bank](#8-sprint-3-off-us-payments-the-switch-and-a-simulated-bank)
9. [Invariants: what is guaranteed and how it is proven](#9-invariants-what-is-guaranteed-and-how-it-is-proven)
10. [Running it yourself](#10-running-it-yourself)
11. [Known gaps (on purpose) and what comes next](#11-known-gaps-on-purpose-and-what-comes-next)
12. [Glossary](#12-glossary)

---

## 1. What Settle is

Settle is a **payment ledger and switch simulator**. It is a portfolio project that shows how a payment platform moves money **exactly once**, even when networks, other banks and its own processes fail.

It plays the role of a small bank ("the home institution", bank code `SETTLE`) that:

- holds customer accounts in a **double-entry ledger**,
- accepts payment requests through an **HTTP API** that is safe to retry,
- pays customers at the same bank directly (**on-us**),
- sends payments to other banks through a **switch** (**off-us**) and handles their answers,
- and later (Sprints 4–8) survives injected failures, settles net positions with other banks, and reconciles against their statements.

**Simulation only.** There are no real banks or real money. The other banks are simulated by a separate application (`participant-simulator`), and every account is synthetic. The message formats are simplified and *inspired by* ISO 20022 (pacs.008 and pacs.002). They make no claim of compliance.

### The problem it addresses

The naive design, `UPDATE accounts SET balance = balance - x`, breaks as soon as real-world conditions apply:

| Real-world condition | What goes wrong naively |
|---|---|
| Two transfers hit one account at once | Lost update: one debit overwrites the other, and money appears from nowhere |
| A client times out and retries | The payment happens twice |
| Another bank answers twice, or late | The payment is credited or refunded twice |
| The process crashes between "debit" and "tell the other bank" | Money leaves the customer and goes nowhere |
| A timeout is treated as a failure | The customer is refunded for a payment that actually arrived |

Settle's answer is a set of written-down **invariants** (section 9), each enforced by the database or the code and proven by tests. Where it matters, a deliberately naive implementation runs through the same tests and is shown to fail them.

---

## 2. The foundation (before any code)

The first piece of work was planning and documentation, with no implementation yet. It was merged as PR #1.

| Document | What it holds |
|---|---|
| `docs/PROJECT_OVERVIEW.md` | Problem, objectives, scope, intended users |
| `docs/ARCHITECTURE.md` | Components, responsibilities, payment flow diagrams |
| `docs/DOMAIN_MODEL.md` | Financial concepts (accounts, journal entries, postings), entities, the payment state machine |
| `docs/INVARIANTS.md` | The correctness specification: ledger (L1–L6), payment (P1–P4), messaging (M1–M2), settlement (S1–S3) and liveness (V1–V3) invariants |
| `docs/TESTING_STRATEGY.md` | Test layers, failure scenarios, chaos method, and the invariant-to-test mapping |
| `docs/TECH_STACK.md` | Chosen technologies and their trade-offs |
| `docs/ROADMAP.md` | Phases 0–9 and the sprint plan |
| `docs/adr/0001–0008` | Architecture decision records (section 3) |

### How the work is planned

- **Capacity:** 3 hours a day, so a two-week sprint is about 30 hours.
- **Branches:** one per sprint, `sprint-1`, `sprint-2` and so on. Each sprint is one pull request to `main`, and you merge it.
- **Backlog:** GitHub Issues. Each phase has an epic (#2–#12), each sprint a milestone, and each task an issue with acceptance criteria, testing requirements and an estimate.
- **Plan:** 8 sprints for Phases 0–9, finishing around April 2027.

| Sprint | Scope | Status |
|---|---|---|
| 1 | Phase 0 scaffold, Compose, CI and Phase 1 ledger core | Merged (PR #36) |
| 2 | Phase 2 concurrency control and Phase 3 idempotent API | Merged (PR #37) |
| 3 | Phase 4 payment state machine and switch | Merged (PR #48) |
| 4 | Phase 5 failure simulation | Next |
| 5 | Phase 6 reliable messaging (outbox) | Planned |
| 6 | Phase 7 invariant checker and chaos | Planned |
| 7–8 | Phase 8 settlement and reconciliation, Phase 9 observability and load | Planned |

---

## 3. Why this stack

You chose **Java 21+ with Spring Boot** from the options offered, and the rest of the stack follows from that choice and from the project's goal of correctness first. Each decision has an ADR in `docs/adr/`.

| Choice | Why | Alternatives considered |
|---|---|---|
| **Java 25 (LTS)** | Current long-term-support release. Brings virtual threads (cheap concurrency for HTTP calls and tests), records (immutable value types such as `Money`) and sealed types with pattern matching (`PostingResult` is either `Posted` or `Rejected`). Java is also widely used in real payment systems. | Kotlin, Go, TypeScript (ADR-0003) |
| **Spring Boot 4.2** | Mature web, transaction and configuration support, plus first-class Testcontainers integration. Its `TransactionTemplate` gives exact control over transaction boundaries and retries. | Quarkus, Micronaut, plain Jakarta |
| **Maven multi-module** | Three modules (`settle-messages`, `settle-core`, `participant-simulator`) that share message contracts without duplicating code. The Maven wrapper (`./mvnw`) pins the version. | Gradle |
| **Modular monolith + separate simulators** (ADR-0002) | One deployable for Settle keeps transactions local, so the ledger and payment state change atomically. Simulated banks are **separate processes** because the point is to test a real network boundary, with HTTP, timeouts and duplicates. | Microservices from day one, which would add distributed transactions with nothing to show for them |
| **PostgreSQL 18 as system of record** (ADR-0004) | Strong transactions, row locks, `CHECK` constraints, deferred constraint triggers and `SKIP LOCKED`. The database enforces invariants, so even a buggy application cannot break them. | MySQL, event store, NoSQL |
| **Append-only double-entry ledger in integer minor units** (ADR-0005) | Every money movement is a balanced journal entry. History is never edited, and corrections are new reversing entries. Amounts are `bigint` cents (signed, debit positive), never floating point. | Mutable balances, decimal or float amounts |
| **PostgreSQL outbox instead of a broker** (ADR-0006) | The outbox row commits in the same transaction as the state change (invariant M1). Workers claim rows with `SELECT … FOR UPDATE SKIP LOCKED`. This avoids running Kafka or RabbitMQ and the dual-write problem. Arrives in Sprint 5. | Kafka, RabbitMQ |
| **Explicit SQL with Spring `JdbcClient` and Flyway** (ADR-0007) | Every query is visible, so locking (`FOR UPDATE`), conditional updates (`WHERE state = :expected`) and `ON CONFLICT` are written deliberately rather than generated by an ORM. Flyway versions the schema (V1–V9 so far). | JPA/Hibernate, jOOQ |
| **Ordered row locks under READ COMMITTED** (ADR-0008) | Chosen by experiment in Sprint 2 (section 7): it completed 100% of transfers on a hot account, while the alternatives gave up on over 80%. | REPEATABLE READ, SERIALIZABLE, optimistic versioning |
| **Testing tools** | JUnit 5 + AssertJ; **Testcontainers** (real PostgreSQL in tests, never an in-memory fake); **ArchUnit** (module boundaries as tests); jqwik for property tests; Toxiproxy planned for network faults. | H2 or in-memory databases, which don't behave like Postgres for locks and constraints |
| **Docker Compose + GitHub Actions** | `docker compose up --build` runs the whole system. CI runs `./mvnw verify` and builds the Docker images on every push. | |

**Least privilege in the database.** Flyway runs migrations as the schema owner (`settle`). The application connects as `settle_app`, which has only `SELECT` and `INSERT` on history tables (journal entries, postings, transitions, attempts, inbound messages, reversals). It *cannot* update or delete history, even with a bug.

---

## 4. How the code is organised

```
settle/
├── settle-messages/          Shared message contracts (records), used by both apps
├── settle-core/              Settle itself (port 8080)
│   └── src/main/java/dev/settle/core/
│       ├── ledger/           Double-entry ledger: accounts, entries, balances, posting rules
│       ├── db/               TransactionRunner (transactions + retry of deadlocks/serialization failures)
│       ├── invariants/       InvariantChecker: read-only SQL checks for L1–L6, P1, P4
│       ├── idempotency/      Idempotency keys, fingerprints, stored responses
│       ├── payments/         Payment lifecycle: service, state machine, router, status reports
│       ├── paymentswitch/    Participants, outgoing instructions, delivery attempts, inbound log
│       └── api/              HTTP controllers and error handling
│   └── src/main/resources/db/migration/   Flyway migrations V1–V9
├── participant-simulator/    A simulated participant bank (port 8090)
├── scripts/demo.sh           End-to-end demo against the running stack
├── compose.yaml              postgres + settle-core + sim-bank-a
└── docs/                     Design docs, ADRs, invariants, roadmap
```

**Module rules are tests.** `ArchitectureTest` (ArchUnit) fails the build if, for example:

- `ledger` depends on anything above it (payments, API),
- `paymentswitch` touches the ledger or payments (the switch moves messages, never money),
- `idempotency` knows about payments,
- anything outside `ledger` uses `LedgerRepository` directly.

---

## 5. How the app works

### 5.1 The ledger in one minute

- An **account** has a type (ASSET, LIABILITY, EQUITY, INCOME, EXPENSE), a currency and a normal side. Customer accounts are **liabilities** of the bank, because the bank owes the customer that money, and their codes start with `CUST-`.
- A **journal entry** is one business event, such as "Alice paid Bob R120". It has two or more **postings**, and the postings sum to zero (debits positive, credits negative).
- Each account has a **cached balance** row (`account_balance`) updated in the same transaction as its postings, with a version number. It can always be recomputed from the postings (invariant L4).
- A customer account has a **floor** of 0: its holder balance can never go negative (L6).

Example: Alice pays Bob R120.00 on-us.

| Account | Debit | Credit |
|---|---|---|
| Alice (liability) | 12 000 | |
| Bob (liability) | | 12 000 |

The bank owes Alice R120 less and Bob R120 more. The entry sums to zero.

### 5.2 Internal accounts

| Account | Purpose |
|---|---|
| `IN-TRANSIT-ZAR` | Money taken from payers for off-us payments that haven't cleared or been reversed yet |
| `DUE-TO-<BANK>-ZAR` | What Settle owes another bank for payments that bank has accepted, until settlement (Sprint 7) |
| `SIM-FUNDING-ZAR` | Source of synthetic deposits made through the `/sim` endpoints |

### 5.3 Payment states

```
RECEIVED ─┬─> REJECTED                       (validation or funds failure, no ledger effect)
          ├─> COMPLETED                      (on-us, done in one transaction)
          └─> ACCEPTED ─┬─> ROUTED ─┬─> CLEARED ──> SETTLED (Sprint 7)
                        │           └─> REVERSED
                        └─> UNKNOWN ─> ROUTED / CLEARED / REVERSED   (timeouts, Sprint 4)
```

Terminal states: `REJECTED`, `COMPLETED`, `REVERSED`, `SETTLED`. Every transition:

- is checked against the allowed set (`PaymentState.canTransitionTo`),
- is a **conditional update** (`UPDATE payment … WHERE id = :id AND state = :from`), so a racing or repeated transition changes nothing instead of silently overwriting,
- is logged in the append-only `payment_transition` table.

### 5.4 On-us payment (both accounts at Settle)

`POST /payments` with `payeeAccountId`, in **one transaction**:

1. Claim the idempotency key.
2. Insert the payment (`RECEIVED`).
3. Lock both balances in ascending account-id order and check the payer's floor.
4. Post `ON_US_TRANSFER` (debit payer, credit payee) and move to `COMPLETED`. If funds are short, move to `REJECTED` with reason `INSUFFICIENT_FUNDS` and post nothing.
5. Store the response against the key. Return **201**.

### 5.5 Off-us payment (beneficiary at another bank)

`POST /payments` with a `beneficiary` (`bankCode`, `accountNumber`, `name`):

```
Client        Settle                                   Simulated bank (SIMA)
  │  POST /payments  │                                        │
  │─────────────────>│ Tx 1: payment ACCEPTED,                │
  │                  │   PAYMENT_ACCEPTED: payer → in-transit │
  │<──── 202 ────────│                                        │
  │                  │ after commit: store instruction        │
  │                  │   (stable message id), send it ───────>│ dedupe by message id
  │                  │<──────────────── 202 acknowledged ─────│
  │                  │ Tx 2: ACCEPTED → ROUTED                │
  │                  │                                        │ decide: account exists?
  │                  │<── POST /participants/SIMA/status-reports (ACSC or RJCT)
  │                  │ Tx 3: record report by message id, and │
  │                  │   ACSC: ROUTED → CLEARED, PAYMENT_CLEARED: in-transit → due-to SIMA
  │                  │   RJCT: ROUTED → REVERSED, PAYMENT_REVERSED: in-transit → payer
```

Ledger entries for one off-us payment:

| Transition | Entry type | Debit | Credit |
|---|---|---|---|
| `RECEIVED → ACCEPTED` | `PAYMENT_ACCEPTED` | Payer | In transit |
| `ACCEPTED → ROUTED` | none | | |
| `ROUTED → CLEARED` | `PAYMENT_CLEARED` | In transit | Due to participant |
| `ROUTED → REVERSED` | `PAYMENT_REVERSED` | In transit | Payer |

A reversal **never edits** the original entry. A new reversing entry is posted, and a `reversal` row links the original entry, the reversing entry and the reason (for example `AC01: no account …`).

### 5.6 API cheat sheet

| Method and path | Purpose |
|---|---|
| `POST /payments` (header `Idempotency-Key`) | Create a payment (on-us: `payeeAccountId`; off-us: `beneficiary`). 201 if final, 202 if accepted |
| `GET /payments/{id}` | Payment state, reason, entry |
| `GET /accounts/{id}` | Account and balance |
| `POST /sim/accounts`, `POST /sim/accounts/{id}/deposits` | Synthetic accounts and funding (simulation only) |
| `POST /participants/{code}/status-reports` | Called by other banks with ACSC or RJCT |
| `GET /swagger-ui.html` | Interactive API docs (`/` redirects here) |
| `GET /actuator/health` | Health check |

Errors use RFC 9457 problem details, with types `invalid-request` (400), `invalid-payment` (422), `idempotency-key-reused` (422), `idempotency-request-in-progress` (409 + `Retry-After`) and `not-found` (404).

---

## 6. Sprint 1: the ledger core

**Goal:** a ledger that cannot be corrupted, plus project scaffolding. **Merged:** PR #36, 55 tests.

### What was built

- **Scaffold:** Maven multi-module build, Spring Boot app, Docker Compose (Postgres + settle-core), GitHub Actions CI, `.dockerignore` and enforcer rules (Java ≥ 25).
- **Schema (V1–V6):**
  - V1–V2: `account`, `journal_entry`, `posting`, `account_balance`.
  - V3: **L1** deferred constraint trigger (each entry balances and has ≥ 2 postings, checked at commit) and **L2** trigger (one currency per entry).
  - V4: **L3** append-only. Triggers reject `UPDATE`/`DELETE` on history, and the `settle_app` role has no such grants.
  - V5: a trigger creates the `account_balance` row whenever an account is created.
  - V6: `normal_sign`, `holder_floor` and the `CHECK` that a cached balance never passes its floor (**L6**).
- **Ledger API (`Ledger`):** `openAccount`, `post`, `tryPost` (returns `Posted` or `Rejected` instead of throwing for business failures), `balance`, `verifyBalances`. Typed values: `Money`, `AccountId`, `JournalEntryRequest` with a builder.
- **InvariantChecker:** read-only SQL queries that return violating rows for L1, L2, L4 (missing balance row; cached ≠ sum of postings), L5 (each currency sums to zero) and L6.
- **InvariantCheckExtension:** runs the checker **after every integration test**, so any test that leaves the database inconsistent fails.

### Key ideas to understand

- **Defence in depth.** Invariants are enforced by the database (constraints, triggers, grants), not only by Java. Tests prove this by bypassing the application and trying to write bad data directly.
- **Planted violations.** `InvariantCheckerTest` disables triggers in a rolled-back transaction (`session_replication_role = replica`), plants a broken state and checks that the checker reports it. This proves the checker can actually catch problems.
- **Integer minor units.** R12.34 is stored as `1234`. No floating-point rounding errors are possible.

---

## 7. Sprint 2: concurrency and the idempotent payments API

**Goal:** correct under concurrency and safe to retry. **Merged:** PR #37, 100 tests.

### Concurrency (Phase 2)

- **`TransactionRunner`** wraps every write in a transaction. On deadlock (`40P01`) or serialization failure (`40001`) it retries up to 5 times with jittered backoff, and only at the outermost transaction (retrying a nested one would be meaningless).
- **Posting algorithm (ADR-0008):** READ COMMITTED isolation, then `SELECT … FOR UPDATE` on the affected `account_balance` rows **in ascending account-id order**. Then check floors, insert postings and update the cached balances. A fixed lock order means two opposite transfers (A→B and B→A) can never deadlock each other.
- **The experiment** (`docs/design/concurrency-experiments.md`, run with `./mvnw -pl settle-core test -Pbenchmark`):
  - A **naive read-modify-write** transfer lost updates (L4) and overdrew accounts (L6). The tests catch it.
  - On one **hot account** with 32 concurrent writers, **ordered locks completed 800/800 transfers** (~520 per second here).
  - **REPEATABLE READ, SERIALIZABLE and optimistic versioning** stayed correct but **gave up on over 80%** of transfers after 5 retries. SERIALIZABLE also produced around 190 false-positive retries on a spread-out workload.
  - Conclusion: on contended accounts, waiting for a lock beats failing and retrying.

### Idempotent payments API (Phase 3)

- `POST /payments` requires an **`Idempotency-Key`** header.
- In one transaction: insert the key row first (`ON CONFLICT DO NOTHING`, `lock_timeout` 2 s), do the work, then store the response status and body against the key.
- The request **fingerprint** is a SHA-256 of the parsed request, so formatting differences don't matter.
  - Same key and same fingerprint returns the **stored response** with header `Idempotent-Replayed: true`. Nothing is processed again.
  - Same key and different fingerprint returns **422** `idempotency-key-reused`.
  - Same key while the first request is still running returns **409** with `Retry-After: 1`.
- **Proof:** 20 simultaneous requests with one key produce exactly one payment and one ledger entry (`ConcurrentDuplicateRequestTest`).
- Payment table (V7) with the state machine and append-only `payment_transition`. A unique index allows one journal entry per payment per entry type.
- Idempotency table (V8).
- Docker image, `scripts/demo.sh` (retry, key reuse, overdraft) and the README "60-second evidence" section.

---

## 8. Sprint 3: off-us payments, the switch and a simulated bank

**Goal:** payments that leave Settle, go to another bank over HTTP, and come back cleared or reversed, with every step recorded and nothing applied twice. **Merged:** PR #48. Tests: settle-core 135, settle-messages 3, participant-simulator 5.

### Issues delivered

| Issue | What it delivered |
|---|---|
| #38 | Design doc `docs/design/off-us-payments.md`: flow, entries per transition, message fields, known gap, early and duplicate callbacks |
| #40 | `settle-messages`: `CreditTransferInstruction` (pacs.008-like), `PaymentStatusReport` (pacs.002-like), `TransactionStatus` (`ACSC` accepted, `RJCT` rejected), reason codes (`AC01` incorrect account, `AM04` insufficient funds, `NARR` narrative) |
| #39 | V9 schema: `participant` routing table, off-us beneficiary columns on `payment` (exactly one of payee or beneficiary), `payment_instruction`, `payment_attempt`, `inbound_message`, `reversal`, all append-only. Participants are synced from config at start-up, and internal accounts are created on first use |
| #41 | Off-us acceptance through `POST /payments` with `beneficiary`: validates the payer, rejects unknown banks and Settle's own code, posts `PAYMENT_ACCEPTED`, returns 202 |
| #43 | The **simulated bank** (`participant-simulator`) |
| #42 | **Routing** through the switch |
| #44 | **Inbound status reports**, applied exactly once |
| #45 | **End-to-end tests** and P1/P4 invariant checks |
| #46 | `sim-bank-a` in Docker Compose, the off-us demo and README updates |

Also merged during the sprint: PR #47, which publishes Postgres on host port **5433** by default (`SETTLE_DB_PORT` to change it) so it doesn't clash with a local PostgreSQL. It also made the Docker build show progress, and `/` now redirects to the API docs.

### Routing (#42) in detail

- `OffUsRouter` registers an **after-commit** hook in the accepting transaction. The other bank is never told about a payment that then rolls back.
- `PaymentSwitch.dispatch` builds the instruction once and stores it in `payment_instruction` (one per payment, unique `payment_id`). A resend reuses the **same message id**, so the receiving bank can deduplicate.
- `ParticipantClient` sends it with the JDK `HttpClient` and a 2 s timeout, then classifies the result as `DELIVERED`, `HTTP_ERROR`, `TIMEOUT` or `CONNECTION_ERROR`. Every attempt is written to `payment_attempt` with its duration.
- On acknowledgement: conditional `ACCEPTED → ROUTED`. On failure the payment stays `ACCEPTED` (see known gaps).
- The `paymentswitch` package never touches money. ArchUnit enforces this.

### Status reports (#44) in detail

`POST /participants/{code}/status-reports`, handled by `StatusReportHandler` in **one transaction**:

1. Already seen this report's message id? Return `DUPLICATE` and do nothing (**M2**).
2. Find the instruction by `originalMessageId`. It must have been sent **to this bank**, so a bank cannot report on another bank's payment. Otherwise record `UNMATCHED`.
3. Lock the payment row (`SELECT … FOR UPDATE`).
4. If the payment is still `ACCEPTED`, the report proves the instruction arrived, so record `ACCEPTED → ROUTED` first. This handles the bank answering before Settle's own `ROUTED` update.
5. If the payment is `ROUTED` or `UNKNOWN`:
   - `ACSC` posts `PAYMENT_CLEARED` and moves to `CLEARED`.
   - `RJCT` posts `PAYMENT_REVERSED`, inserts a `reversal` row and moves to `REVERSED`, with the reason code on the payment.
6. If the payment is already final, record `IGNORED` (for example, a late RJCT after CLEARED).
7. Record the report in `inbound_message` **in the same transaction**. If two copies arrive at the same instant, the second hits the unique key, its whole transaction rolls back, and it returns `DUPLICATE`.

Proven by `StatusReportTest`: 10 concurrent deliveries of one report give exactly 1 `APPLIED` and 9 `DUPLICATE`, with one clearing entry.

### The simulated bank (#43)

- `POST /instructions`: checks that it is the creditor agent, deduplicates by message id, acknowledges immediately with 202, then sends the status report **asynchronously** after a delay (`SIM_REPORT_DELAY`, 1 s in Compose so the demo shows ACCEPTED first).
- Unknown beneficiary account returns `RJCT AC01`, non-ZAR returns `RJCT NARR`, and a known account is credited with `ACSC`.
- Retries its callback to Settle up to 5 times if Settle is unreachable.
- `GET /instructions/{id}` (status enquiry, used for timeouts in Sprint 4), `GET /accounts/{account}`, `PUT /admin/settings` (callback URL and delay, for tests).
- State is in memory. Accounts B-100, B-200 and B-300 exist at `SIMA`.

### End-to-end tests and payment invariants (#45)

- `EndToEndTest` starts the simulator **as a second application** next to Settle. The two talk real HTTP in both directions. It covers: a payment clears; a payment to an unknown account is reversed and the payer refunded; 20 mixed payments all reach a final state with correct balances.
- New checker queries:
  - **P1:** no payment has a repeated entry type, and none is both cleared and reversed.
  - **P4:** each payment's state matches its exact set of entries (for example `CLEARED` means exactly `PAYMENT_ACCEPTED` + `PAYMENT_CLEARED`); every payment entry moves exactly the payment amount; no entry references a missing payment.
- Each new check has a planted-violation test.

---

## 9. Invariants: what is guaranteed and how it is proven

| Invariant | Meaning | Enforced by | Proven by | Since |
|---|---|---|---|---|
| L1 Balanced | Each entry's postings sum to zero, with ≥ 2 postings | Deferred constraint trigger | Direct-SQL tests, checker | Sprint 1 |
| L2 One currency | All postings in an entry share its currency | Trigger + ledger API | Tests, checker | Sprint 1 |
| L3 Append-only | History is never updated or deleted | Triggers + no grants | `AppendOnlyLedgerTest` | Sprint 1 |
| L4 Derivable balances | Cached balance = sum of postings | Same-transaction update | Property test, checker | Sprint 1 |
| L5 Conservation | Each currency sums to zero | Follows from L1 | Checker | Sprint 1 |
| L6 Floor | No balance passes its floor at commit | Locked check + `CHECK` | Concurrency tests (naive fails), checker | Sprint 1–2 |
| P1 Exactly-once effect | ≤ 1 entry per payment per type; never cleared *and* reversed | Unique index, state machine, inbound dedupe | Duplicate and concurrent-report tests, checker | Sprint 2–3 |
| P2 Idempotent requests | One key, one payment; reuse rejected | Key table + fingerprint | API and concurrent-duplicate tests | Sprint 2 |
| P3 Legal transitions | Only allowed moves; terminal is final | Conditional updates, transition log | `PaymentStateTest` | Sprint 2 |
| P4 Ledger matches lifecycle | State matches entries and amounts | Same-transaction writes | Status-report and E2E tests, checker | Sprint 3 |
| M2 Inbound dedupe | A message id is applied at most once | `inbound_message` PK in same transaction | `StatusReportTest`, simulator tests | Sprint 3 |
| M1, S1–S3, V1–V3 | Outbox atomicity, settlement, liveness | | | Sprints 4–8 |

The checker runs **after every integration test**. If any test leaves the database in a state that breaks a ledger or payment invariant, that test fails.

---

## 10. Running it yourself

Prerequisites: JDK 25 and Docker.

```bash
./mvnw verify                 # all tests (Testcontainers starts a real PostgreSQL)
docker compose up --build     # postgres (host 5433), settle-core :8080, sim-bank-a :8090
./scripts/demo.sh             # once the log shows "Started SettleApplication"
```

The demo runs in order:

1. An on-us payment (201 `COMPLETED`).
2. The same request retried (`Idempotent-Replayed: true`, same payment id).
3. The key reused with a different amount (422).
4. An overdraft attempt (`REJECTED`, `INSUFFICIENT_FUNDS`).
5. An off-us payment to `SIMA`/`B-100` (202 `ACCEPTED`, then `CLEARED`).
6. An off-us payment to an unknown account (`REVERSED`, `AC01`, money back).

Ports can be changed with `SETTLE_DB_PORT`, `SETTLE_PORT` and `SIM_BANK_A_PORT`. Point the demo at another port with `SETTLE_URL`. Connect to the database with `psql -h localhost -p 5433 -U settle settle` (password `settle`).

Useful queries to explore what happened:

```sql
SET search_path = settle;
SELECT id, state, amount, rejection_reason FROM payment ORDER BY created_at DESC LIMIT 10;
SELECT payment_id, from_state, to_state, cause FROM payment_transition ORDER BY id DESC LIMIT 20;
SELECT entry_type, reference, created_at FROM journal_entry ORDER BY id DESC LIMIT 20;
SELECT outcome, http_status, duration_ms FROM payment_attempt ORDER BY id DESC LIMIT 10;
SELECT message_id, outcome, detail FROM inbound_message ORDER BY received_at DESC LIMIT 10;
```

---

## 11. Known gaps (on purpose) and what comes next

**The commit-then-send gap.** Accepting a payment (transaction 1) and sending the instruction (after commit) are separate steps. If Settle crashes in between, or the send fails or times out, the payment stays `ACCEPTED`. The payer's money sits in transit and nothing retries it. This is deliberate. The gap is documented and visible, and the next sprints show it and then fix it:

| Sprint | Phase | What it adds |
|---|---|---|
| 4 | Phase 5: failure simulation | The simulator misbehaves on purpose (timeouts, duplicates, out-of-order reports, crashes). Timeouts move payments to `UNKNOWN`, and a **status enquiry** decides before any reversal, because a timeout is never assumed to be a failure. Stuck payments are made visible |
| 5 | Phase 6: reliable messaging | A **transactional outbox** written in transaction 1 (M1), with a relay worker using `SKIP LOCKED`, at-least-once delivery and dead letters |
| 6 | Phase 7: invariant checker + chaos | Randomised chaos runs with seeds; the checker must stay clean and every payment must reach a final state (V1, V2) |
| 7–8 | Phases 8–9 | Settlement cycles netting `DUE-TO` positions (S1–S3), reconciliation against bank statements (V3), metrics, tracing and load tests |

Still open from Sprint 1: **#16**, your review of the ADRs and invariants. ADR-0003 is Accepted, and ADR-0001, 0002 and 0004–0008 are still Proposed until you review them.

---

## 12. Glossary

| Term | Meaning |
|---|---|
| **On-us** | Payer and payee are both at Settle, so the payment is settled internally in one transaction |
| **Off-us** | The payee is at another bank, so the payment goes through the switch |
| **Participant** | Another bank connected to the switch (here only simulated: `SIMA`) |
| **Switch** | The component that routes payment instructions to participants and receives their answers |
| **Instruction** | The message telling the beneficiary's bank to credit its customer (like pacs.008) |
| **Status report** | That bank's answer: `ACSC` accepted or `RJCT` rejected (like pacs.002) |
| **Clearing** | The beneficiary bank accepting the payment. Settle now owes that bank (`DUE-TO`) |
| **Settlement** | Banks actually paying each other the net amounts owed (Sprint 7) |
| **Reversal** | A new entry that undoes an earlier one. The original is never edited |
| **Idempotency key** | A client-chosen id that makes retrying a request safe |
| **Fingerprint** | A hash of the request body, used to detect a key reused for a different request |
| **Minor units** | The smallest currency unit (cents). R1.00 = 100 |
| **Invariant** | A rule that must always hold, for example "every entry balances" |
| **Outbox** | A table of messages to send, written in the same transaction as the change that needs them |
| **ADR** | Architecture decision record: a short document explaining one decision and its alternatives |
