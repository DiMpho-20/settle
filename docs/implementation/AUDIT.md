# Implementation audit

State of `main` after Sprint 10 (31 December 2026), checked in the code and by running the tests, not taken from earlier sprint notes. The third column names the milestone that deals with a finding. What has been done since is in [Implementation status](IMPLEMENTATION_STATUS.md).

## Complete and verified

| Area | Evidence |
|---|---|
| Double-entry ledger, append-only history, derived balances | Triggers and permissions in V2 to V6, V15, V16; `BalancedEntryConstraintTest`, `AppendOnlyLedgerTest`, `CachedBalancePropertyTest` |
| Concurrent postings and overdraft floors | Row locks in a fixed order; `HotAccountConcurrencyTest`, which a naive version fails |
| Idempotent requests | Key, fingerprint and response stored in the payment's transaction; `IdempotencyApiTest`, `ConcurrentDuplicateRequestTest`. Keys do not expire |
| Outbox, retries and dead letters | `Outbox`, `InstructionRelay`; `CrashBetweenStepsTest`, `DeliveryRetryTest` |
| Unknown outcomes, enquiries and refunds only on evidence | `PaymentResolver`; `UnknownOutcomeTest`, `FailureScenariosTest` |
| Settlement cycles and reconciliation of one bank | `SettlementTest`, `ReconciliationTest`, `SettlementEndToEndTest` |
| Invariant checker and chaos runs | `InvariantCheckerTest`, `ChaosTest`, nightly in CI |
| Correlation ids, metrics, traces | `TraceabilityTest`, `MetricsTest` |

Delivery to a bank is **at least once**. A bank recognises a repeated instruction by its message id, and Settle recognises a repeated report the same way, so the *effect* on the books happens once. Settle does not claim exactly-once delivery.

## Implemented but needs improvement

| Finding | Consequence | Milestone |
|---|---|---|
| The rules about a payment's state and amount were kept only by the application | An error in a later change could alter a finished payment | 2 |
| Message ids of different banks shared one space, and a reused id with other content was taken for a repeat | A report could be lost without anyone noticing | 2 |
| One refused statement held up all later ones of that bank | Later days stayed unchecked | 2 |
| The operator's name on an action was typed, also with a login | An action could carry another person's name | 3 |
| No limit on failed logins | A password could be guessed at full speed | 3 |
| The operator desk ran ten queries for each open payment | Slow exactly when many payments are stuck | 3 |
| The tests did not show that each safeguard is needed | A safeguard could be removed without a failing test | 4 |

## Partially implemented

| Finding | Missing | Milestone |
|---|---|---|
| Several instances | Work is claimed with row locks, so the design allows it, but nothing had tested it and it was not documented | 5 |
| Several banks | Banks are rows in a table and the simulator takes its code from its configuration, but only one ran, and the failure lab knew only that one | 7 |
| Backup | No procedure. PostgreSQL's own tools worked, but nobody had restored anything | 3 |
| Browser tests | Done by hand each sprint, not repeatable | 4 |

## Not implemented

| Capability | Milestone |
|---|---|
| Guest access: looking without being able to act | 6 |
| Incoming payments and settlement in both directions | 8 |
| Removing old operational rows | 5 |
| Changing the database password of the application's role | 5 |

## Blocked by a dependency

| Item | Depends on |
|---|---|
| Deployment and its verification | A decision by the project owner. The Render description is tested only as far as the Compose stack goes |
| GitHub milestones for this work | Kept in this folder instead |

## What a portfolio release needs

**Required:** the milestones below. **Recommended:** retention, password rotation, tests that remove a safeguard. **Optional future work:** dividing the in-transit account to raise the throughput to other banks, currency conversion, several operators with roles.
