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
| **7. Invariant checker and chaos** | Proof under random failure | SQL invariant checker (CLI and post-test hook); fault points inside Settle; network faults; random step-by-step tests; seeded chaos runner; nightly CI job | Chaos runs with recorded seeds end with zero violations; results published in README | 30 |
| **8. Settlement and reconciliation** | Prove independent records agree | Settlement cycles and cut-off; net positions and settlement entries; camt.053-like statements from simulators; matching rules with reasons; exception queue | S1–S3 and V3 tests pass, including cut-off boundaries and injected mismatches; reruns post nothing | 35 |
| **9. Observability and load** | Make behaviour visible and measured | Correlation ids end to end; metrics; OpenTelemetry tracing; load tests | Honest throughput and latency numbers published with hardware details | 20 |
| **10. Extensions** | Depth where interest leads | Multi-currency and FX; account partitioning with consistency analysis; rules-based limits/fraud engine; ~~minimal operator console~~ (built after Phase 6, see [ADR-0010](adr/0010-operator-console-as-static-pages.md)) | Each scoped and approved separately | — |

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

At this pace the first demonstrable milestone (end of Phase 3) lands after Sprint 2, and the priority phases (0–7) after about Sprint 6. Each sprint is broken into issues when it starts; later sprints are epics until then. Sprints 1–6 are merged and Sprint 7 is in review.

## Why this order

- The ledger comes before payments because every later invariant depends on balanced, immutable entries.
- Concurrency comes before the API so the API is built on a posting path already proven safe.
- Failure simulation (5) comes before the outbox (6) on purpose: building the failure scenarios first shows concretely which messages get lost without an outbox, which motivates and tests the fix.
- Settlement comes after chaos testing because it relies on payment states and ledger entries already being trustworthy.

## Working practices

- One branch per sprint (`sprint-1`, `sprint-2`, …), with commits that reference their issue numbers. The sprint's pull request merges into `main` when CI is green and the work is reviewed. Large sprints can merge mid-sprint and continue on the same branch.
- After each feature: run the relevant tests, run quality checks, update docs, commit, push, report the commit hash.
- Each phase starts with a short design note or ADR and ends with the invariant-to-test table in [TESTING_STRATEGY.md](TESTING_STRATEGY.md) updated.
