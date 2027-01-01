# Roadmap

Settle is built in phases. Each phase ends with something demonstrable and with the invariants it introduces covered by tests. Phases 0–7 are the priority; **Phases 0–3 alone must already be a solid, demonstrable project**.

Planning assumption: two-week sprints at about 3 hours a day. Each sprint is planned at roughly **30 hours** of work, leaving slack for learning, review and days off; capacity is reduced around exams. Estimates are rough and will be revised after Sprint 1 gives real velocity data. Sprint work lives on a branch named `sprint-N` and the backlog is tracked in GitHub Issues with one milestone per sprint.

```mermaid
flowchart LR
    P0[0 Foundation] --> P1[1 Ledger core]
    P1 --> P2[2 Concurrency]
    P2 --> P3[3 Idempotent API]
    P3 --> P4[4 State machine + switch]
    P4 --> P5[5 Failure simulation]
    P5 --> P6[6 Outbox + sagas]
    P6 --> P7[7 Invariant checker + chaos]
    P7 --> P8[8 Settlement + reconciliation]
    P8 --> P9[9 Observability + load]
    P9 --> P10[10 Extensions]
    classDef core fill:#e8f1ff,stroke:#3b6fd8;
    class P1,P2,P3 core;
```

| Phase | Goal | Key deliverables | Exit criteria (evidence) | Est. hours |
|---|---|---|---|---|
| **0. Foundation** | Agree what we are building and how | Docs, invariants draft, ADRs, repository, issue backlog, CI skeleton | Docs reviewed and approved; CI runs an empty build | 10 |
| **1. Ledger core** | A correct, append-only double-entry ledger | Schema and Flyway migrations for accounts, journal entries, postings, balances; ledger module API; database constraints and triggers for L1–L3 | Tests for L1–L5 pass, including attempts to insert unbalanced entries, mix currencies or mutate history | 20 |
| **2. Concurrency control** | Safe transfers on hot accounts | Lock-ordered posting, overdraft floors, retry policy; naive implementation kept in tests for comparison; isolation-level comparison write-up and ADR | Concurrent tests pass for Settle and **fail for the naive version** (L4, L6); no unhandled deadlocks | 16 |
| **3. Idempotent payment API** | Safe client retries | `POST /payments` and `GET /payments/{id}`; idempotency key table with fingerprint and stored response; in-flight duplicate handling; on-us transfers end to end | P2 tests pass for sequential and concurrent duplicates; Docker Compose runs the API. **First demonstrable milestone** | 18 |
| **4. State machine and switch** | Off-us payments to well-behaved participants | Payment state machine with transition log; switch routing; one simulated bank process; pacs.008/002-like messages; clearing entries | Happy-path off-us payment clears end to end across processes; P3 and P4 tests pass | 25 |
| **5. Failure simulation** | Correct behaviour when participants misbehave | Configurable behaviour profiles (timeout, delay, duplicate, reorder, reject, crash); `UNKNOWN` state; status enquiry; explicit reversals | Timeout-but-succeeded and timeout-never-arrived scenarios resolve correctly; no reversal without evidence | 30 |
| **6. Reliable messaging** | Nothing committed is lost, nothing applied twice | Transactional outbox and relay with `SKIP LOCKED`; inbound message dedup; retries with backoff; dead-letter queue; audited manual repair | Crash-between-steps tests pass for M1, M2, P1; dead letters visible | 25 |
| **7. Invariant checker and chaos** | Proof under random failure | SQL invariant checker (CLI and post-test hook); fault points inside Settle; network faults; random step-by-step tests; seeded chaos runner; nightly CI job | Chaos runs with recorded seeds end with zero violations; results published in [Chaos testing](chaos-testing.md#results) | 30 |
| **8. Settlement and reconciliation** | Prove independent records agree | Settlement cycles and cut-off; net positions and settlement entries; camt.053-like statements from simulators; matching rules with reasons; exception queue | S1–S3 and V3 tests pass, including cut-off boundaries and injected mismatches; reruns post nothing | 35 |
| **9. Observability and load** | Make behaviour visible and measured | Correlation ids end to end; metrics; OpenTelemetry tracing; load tests | Honest throughput and latency numbers published with hardware details | 20 |
| **10. Extensions** | Optional ideas, not planned (decided 2026-12-23) | Multi-currency and FX; account partitioning with consistency analysis; rules-based limits/fraud engine; ~~minimal operator console~~ (built after Phase 6, see [ADR-0010](../adr/0010-operator-console-as-static-pages.md)) | Each scoped and approved separately | — |

## Sprint plan

| Sprint | Branch | Scope | Planned hours |
|---|---|---|---|
| 1 | `sprint-1` | Finish Phase 0 (scaffold, Compose, CI) and Phase 1 ledger core | ~32 |
| 2 | `sprint-2` | Phase 2 concurrency control and Phase 3 idempotent API | ~34 |
| 3 | `sprint-3` | Phase 4 state machine and switch | ~25 |
| 4 | `sprint-4` | Phase 5 failure simulation | ~30 |
| 5 | `sprint-5` | Phase 6 reliable messaging | ~25 |
| 6 | `sprint-6` | Phase 7 invariant checker and chaos | ~30 |
| 7 | `sprint-7` | Phase 8 settlement and reconciliation | ~35 |
| 8 | `sprint-8` | Phase 9 observability and load | ~20 |
| 9 | `sprint-9` | Findings of the pre-release audit, R-01 to R-09 | ~30 |
| 10 | `sprint-10` | Settlement in the console, a seventh lab failure, documentation, R-10 to R-13 | ~30 |
| 11 | `sprint-11` | Remaining findings of the audit, R-14 to R-21 | ~40 |
| 12 | `sprint-12` | Several instances and guest access, R-22 to R-26 | ~25 |
| 13 | `sprint-13` | Several banks, incoming payments | ~40 |

At this pace the first demonstrable milestone (end of Phase 3) lands after Sprint 2, and the priority phases (0–7) after about Sprint 6. Each sprint is broken into issues when it starts; later sprints are epics until then. Sprints 1 to 10 are merged. Sprints 9 to 13 follow an audit of the finished system and are described below.

## Sprint 9: findings of the audit

| ID | Requirement | Main tests |
|---|---|---|
| R-01 | A bank that stalls cannot hold up background work ([ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md)) | `OffUsRoutingTest`, `StalledBankTest`, `BackgroundJobsTest` |
| R-02 | A bank's token is checked before its report is read, and request bodies are limited | `RequestLimitsTest` |
| R-03 | Different requests never have the same idempotency fingerprint | `SubmitPaymentTest`, `IdempotencyApiTest` |
| R-04 | PostgreSQL closes committed ledger entries and refuses clearing plus reversal (V15, V16) | `AppendOnlyLedgerTest`, `ClearedOrReversedConstraintTest`, `LedgerRulesMigrationTest` |
| R-05 | The invariant checker knows which accounts each entry moves money between | `InvariantCheckerTest` |
| R-06 | Simultaneous first payments in a currency share its internal accounts | `NewCurrencyConcurrencyTest` |
| R-07 | Waits for the database are bounded, and one locked account cannot stop the rest ([ADR-0014](../adr/0014-every-wait-for-the-database-is-bounded.md)) | `LockContentionTest`, `AccountGateTest`, `FrozenDatabaseTest` |
| R-08 | Input is read strictly, also from banks, and every error has the same form | `StrictInputTest`, `UnknownOutcomeTest`, `ReconciliationTest` |
| R-09 | CI runs the Compose stack and the demo; local ports are private; dependencies are watched | The CI job "Compose stack and demo" |

The description of pull request #61 has R-04 and R-05 the wrong way round. This table is right.

## Hardening after Sprint 9

| ID | Requirement | Main tests |
|---|---|---|
| R-15 | Operators see which statements are refused and why | `ReconciliationTest`, `MetricsTest` |
| | A bank's answer has a largest size | `AnswerSizeTest`, `OffUsRoutingTest` |
| | Refunds to one locked customer leave room for others | `LockContentionTest` |
| | Keys from before V14 are compared with the payment they made | `IdempotencyApiTest` |
| | Libraries and images are checked for published vulnerabilities | [Dependency security](../testing/dependency-security.md) |

Why the limits have the values and the order they have is in [Limits explained](limits-explained.md). What is still open is in [Known gaps](../testing/known-gaps.md).

## Sprint 10: showing it

| ID | Requirement | Where |
|---|---|---|
| R-10 | Settlement cycles, statements and differences in the console, and the ledger entries of a payment | [Operator console](operator-console.md), `ReconciliationTest`, `ConsoleApiTest` |
| R-11 | A failure in the lab where the bank stops halfway through its answer | [Failure lab](operator-console.md#failure-lab), `FailureScenariosTest`, `SimulatedBankHttpTest` |
| R-12 | Documentation that matches the code, a licence and a security policy | This site, `LICENSE`, `SECURITY.md` |
| R-13 | An introduction, a one-page tour and a demo | [Technical tour](../tour.md), [Demo](../demo.md) |

## Sprint 11: the rest of the findings

| ID | Requirement | Main tests |
|---|---|---|
| R-14 | The database protects what a payment is for and how its state moves (V19) | `PaymentRowProtectionTest` |
| R-15 | A refused statement does not hold up later ones | `ReconciliationTest`, `StatementMatcherTest` |
| R-16 | Message ids are kept apart by bank, and a reused one reaches a person (V20) | `StatusReportTest`, `InboundMessageMigrationTest` |
| R-17 | An action carries the name that signed in, and repeated failed logins are slowed down | `OperatorLoginTest`, `LoginThrottleTest` |
| R-18 | The operator desk uses the same number of queries however many payments are open (V21) | `ConsoleApiTest` |
| R-19 | The console is tested in a browser | `ConsoleBrowserTest` |
| R-20 | Every safeguard of the money has a test that notices when it is gone | `scripts/check-safeguards.py` |
| R-21 | Backups can be made, checked and put into use | `BackupAndRestoreTest`, [Backup and restore](../operations/backup-and-restore.md) |

## Sprint 12: more than one Settle, more than one kind of user

| ID | Requirement | Main tests |
|---|---|---|
| R-22 | Several instances work on one database, with sessions in PostgreSQL (V22, [ADR-0015](../adr/0015-several-instances-share-only-the-database.md)) | `TwoInstancesTest`, `SharedSessionTest`, `ChaosTest` |
| R-23 | Guests can look around and change nothing ([ADR-0016](../adr/0016-guest-access.md)) | `GuestAccessTest`, `ConsoleBrowserTest` |
| R-24 | Deleting old rows was decided against: [what is kept](../testing/known-gaps.md#nothing-is-ever-deleted) | |
| R-26 | A changed database password of the application takes effect at the next start | `RolePasswordTest` |
| | A payment that was never sent can be refunded at once | `DeliveryRetryTest`, `ConsoleBrowserTest` |

R-25, splitting the in-transit account to raise throughput, is not planned: [measurements](load-testing.md) show where its limit is, and a simulator does not reach it.

## Sprint 13: several banks, both directions

| ID | Requirement | Main tests |
|---|---|---|
| R-27 | Several banks, each with its own secret, behaviour and share of the work ([ADR-0017](../adr/0017-several-banks-by-configuration.md)) | `SeveralBanksTest`, `EveryBankGetsItsTurnTest`, `ParticipantTokenTest` |
| R-27 | Payments from other banks, credited once, netted and reconciled (V23, [ADR-0018](../adr/0018-incoming-payments-decided-at-once.md)) | `ReceiveInstructionTest`, `IncomingPaymentRowProtectionTest`, `SettlementTest`, `ReconciliationTest`, `PaymentSenderTest`, `ChaosTest` |
| | A flood of requests does not end the process | `FloodTest` |

## Sprint 14: remediation of the audit

The [audit of 1 January 2027](../implementation/AUDIT_REMEDIATION.md) left 24 findings. That page lists each with what was done and its tests. New functions:

| Requirement | Main tests |
|---|---|
| Payments and accounts can be found page by page, and an account has a statement | `PaymentBrowsingTest`, `BrowsingLargeDataTest`, `ConsoleBrowserTest` |
| A payment can be made in the console | `ConsoleBrowserTest` |
| An incoming payment can be returned once (V34, [ADR-0022](../adr/0022-a-return-is-a-payment.md)) | `ReturnIncomingTest` |
| A simulated central bank confirms each settlement (V35, [ADR-0023](../adr/0023-settled-when-the-central-bank-says-so.md)) | `CentralBankTest` |
| Guests can pay from demo accounts and run the failure lab, within limits ([ADR-0025](../adr/0025-guests-may-use-money-of-their-own.md)) | `GuestAccessTest`, `RequestLimitTest` |

The milestones are described in [Milestones](../implementation/MILESTONES.md), and what has been finished in [Implementation status](../implementation/IMPLEMENTATION_STATUS.md).

## Why this order

- The ledger comes before payments because every later invariant depends on balanced, immutable entries.
- Concurrency comes before the API so the API is built on a posting path already proven safe.
- Failure simulation (5) comes before the outbox (6) on purpose: building the failure scenarios first shows concretely which messages get lost without an outbox, which motivates and tests the fix.
- Settlement comes after chaos testing because it relies on payment states and ledger entries already being trustworthy.

How each sprint is planned, reviewed and recorded is in [Methodology](../project/methodology.md).
