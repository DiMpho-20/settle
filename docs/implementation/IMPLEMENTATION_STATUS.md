# Implementation status

Progress of the [milestones](MILESTONES.md). Only what is in the repository counts as finished, and results are from runs that took place.

| Milestone | Sprint | Status |
|---|---|---|
| 1. Repository audit | 11 | Complete |
| 2. Financial core | 11 | Complete |
| 3. Security and operations | 11 | Complete |
| 4. Evidence | 11 | Complete |
| 5. Several instances | 12 | Complete |
| 6. Guest access | 12 | Complete |
| 7. Several banks | 13 | Complete |
| 8. Incoming payments | 13 | Complete |
| 9. Documentation and presentation | 13 | Complete |
| 10. Release check | 13 | Complete |

## Sprint 11

| Item | Built | Tests |
|---|---|---|
| R-14 | Trigger that protects payment rows (V19) | `PaymentRowProtectionTest` |
| R-15 | Later statements are compared while a refused one is asked for again | `ReconciliationTest`, `StatementMatcherTest` |
| R-16 | Message ids kept apart by bank; reused ids raised (V20) | `StatusReportTest`, `InboundMessageMigrationTest` |
| R-17 | Operator name from the login; pause after failed logins | `OperatorLoginTest`, `LoginThrottleTest` |
| R-18 | Operator desk with a fixed number of queries; index for finished payments (V21) | `ConsoleApiTest` |
| R-19 | Browser tests of the console | `ConsoleBrowserTest` |
| R-20 | Check that a test notices each missing safeguard | `scripts/check-safeguards.py` |
| R-21 | Backup, restore and switching over | `BackupAndRestoreTest` |

**Found on the way:** the check of the safeguards showed that no test noticed when balances were read without locking them. The database's own floor still protected the money, but a late payment would have failed with an error instead of being rejected. `HotAccountConcurrencyTest` now covers it.

**Results (31 December 2026):** `./mvnw clean verify` ran 530 tests, all of which passed, on Java 25 and PostgreSQL 18. The 7 browser tests passed. All 16 safeguards are noticed by a test. Two chaos runs of 30 seconds of faults (seeds 1798740200481 and 1798740200482, 2,261 payments) ended without a violation. The Compose stack was upgraded from Sprint 10 with data in it, backed up, restored, switched to the restored database and used again.

**Open risks:** the address used to slow down failed logins comes from the proxy in a deployment, and that has not been tried on the real host. Backups are not encrypted and not scheduled.

## Sprint 12

| Item | Built | Tests |
|---|---|---|
| R-22 | Sessions in the database, so that two instances share a login (V22, [ADR-0015](../adr/0015-several-instances-share-only-the-database.md)); two instances behind a gateway in Compose | `TwoInstancesTest`, `SharedSessionTest`, the chaos run with two instances |
| R-26 | The application role's password is set at every start and can be changed | `RolePasswordTest` |
| R-24 | Decided against: every row is evidence ([known gaps](../testing/known-gaps.md#nothing-is-ever-deleted)) | |
| R-23 | Guest login, off by default ([ADR-0016](../adr/0016-guest-access.md)) | `GuestAccessTest`, `GuestsNotLetInTest`, `ConsoleBrowserTest` |
| R-26 (F-24) | A payment that was never sent can be refunded | `ConsoleBrowserTest`, repair tests |

**Found on the way:**

- A test failed on `main` after Sprint 11, because it left a settlement cycle behind that another test counted. The order in which test classes run differs between machines. The two tests no longer share a currency.
- Signing out could end on the login page without the notice, when a poll of the same page was refused first. The browser test now covers it.

**Results (31 December 2026):** `./mvnw clean verify` ran 547 tests, all of which passed. The 9 browser tests passed. All 19 safeguards are noticed by a test. Two chaos runs with two instances (seeds 1798740657914 and 1798740657915, 1,513 payments) ended without a violation. `scripts/demo-instances.sh`, which kills one of two instances during payments, passed against the Compose stack.

**Open risks:** both instances use one database, which remains a single point of failure. The gateway is one process as well.

## Sprint 13

| Item | Built | Tests |
|---|---|---|
| R-27, several banks | A secret, a profile and a share of the work for each bank ([ADR-0017](../adr/0017-several-banks-by-configuration.md)); a second bank in Compose; choice of bank in the lab | `SeveralBanksTest`, `EveryBankGetsItsTurnTest`, `ParticipantTokenTest`, `BankProfileTest` |
| R-27, incoming payments | Instruction and enquiry endpoints, one decision for each message (V23, [ADR-0018](../adr/0018-incoming-payments-decided-at-once.md)) | `ReceiveInstructionTest`, `IncomingPaymentRowProtectionTest`, `TwoInstancesTest` |
| R-27, netting | One settlement entry for both directions, statements compared in both | `SettlementTest`, `ReconciliationTest`, `StatementMatcherTest`, `SettlementMigrationTest` |
| R-27, the sending bank | Simulated banks repeat, ask after the expiry, and go on after a restart | `PaymentSenderTest`, `BankJournalTest` |
| R-27, console | Page for incoming payments with six things that can go wrong | `ConsoleBrowserTest`, `GuestAccessTest` |

**Found on the way:**

- **F-25, a flood of requests ended the process.** Thousands of simultaneous requests while the database was away used up the memory, and Settle did not recover. The weakness is older than this sprint. Priority P1, because anyone who can reach Settle could cause it. No money was at risk. Fixed with a limit on connections (`FloodTest`, [known gaps](../testing/known-gaps.md#a-flood-of-requests)).
- The simulated bank had two threads for all its calls, so many payments of its own held back its status reports. Each call now has its own virtual thread.
- A guest test used a fixed currency that another test could pick as an unused one, and then failed depending on the order. It now uses one that is never picked.
- The settlement page said "nothing cleared" when a payment had cleared just after the bank booked it in the cycle before.

**Results (1 January 2027):** `./mvnw clean verify` ran 623 tests, all of which passed. The 13 browser tests passed. All 26 safeguards are noticed by a test. Two chaos runs in both directions (seeds 1798756061168 and 1798756061169, 3,116 payments) ended without a violation. Against the Compose stack with two banks, `demo.sh`, `demo-failures.sh`, `demo-incoming.sh`, `demo-settlement.sh`, `demo-difference.sh` and, with two instances, `demo-instances.sh` passed.

**Open risks:** a bank owes for its payments until the cut-off, without a limit. A credited payment cannot be returned. The deployment on Render was rehearsed with one bank and before this sprint. The rest is in [Known gaps](../testing/known-gaps.md).

## Sprint 14

The remediation of the [audit of 1 January 2027](AUDIT_REMEDIATION.md), milestone by milestone.

| Milestone | Built | Tests |
|---|---|---|
| 1. Money | Deposits only to customers and once per key; balances kept by the database (V31, [ADR-0020](../adr/0020-the-database-keeps-the-cached-balances.md)); login attempts counted when they begin | `DepositApiTest`, `BalanceProtectionTest`, `LoginThrottleTest`, `OperatorLoginTest` |
| 2. Failure lab | One broken payment per run with a lifetime of its own (V32, [ADR-0021](../adr/0021-a-lab-run-breaks-one-payment.md)); failures that a bank cannot show are explained; guests may run it | `FailureLabTest`, `SimulatedBankHttpTest`, `ConsoleBrowserTest` |
| 3. Access | Guests with demo accounts of their own ([ADR-0025](../adr/0025-guests-may-use-money-of-their-own.md)), limits for each address, files kept by the browser | `GuestAccessTest`, `RequestLimitTest`, `RequestLimiterTest`, `OperatorLoginTest` |
| 4. Payments and accounts | Lists, statements (V33), the payment form, returns (V34, [ADR-0022](../adr/0022-a-return-is-a-payment.md)) | `PaymentBrowsingTest`, `BrowsingLargeDataTest`, `ReturnIncomingTest`, `ConsoleBrowserTest` |
| 5. Console | Pages for payments and accounts, phone layout, no layout shift | `ConsoleBrowserTest` |
| 6. Settlement | Simulated central bank (V35, [ADR-0023](../adr/0023-settled-when-the-central-bank-says-so.md)), the database's clock ([ADR-0024](../adr/0024-the-database-tells-the-time.md)), a cheaper check in the lab, upgrade of restored backups | `CentralBankTest`, `DatabaseClockTest`, `InvariantCheckerTest`, `BackupAndRestoreTest` |
| 7. Quality and documents | Checkstyle, SpotBugs and ESLint in CI, a described API, this documentation | `PaymentApiTest`, CI |

**Found on the way:**

- The link from the lab to the desk opened the payment without its conflict, so there was nothing to review. The desk now shows what is open about a payment that is opened by its id.
- A bank that answered with the JSON value `null` caused an error in the background job that read it. It now counts as an answer that cannot be used (`UnknownOutcomeTest`, `ReconciliationTest`).
- The password asked for when a customer deletes their account could be guessed faster than the one at the login. Both now count attempts when they begin (`SignUpLimitsTest`).
- A test of returns read what Settle sends to the bank before it was written, and failed when other tests ran first. It now waits for it.

**Results (1 January 2027):** `./mvnw verify` ran 776 tests, all of which passed. The 42 browser tests passed. All 45 safeguards are noticed by a test. Two chaos runs of 45 seconds with two instances and payments in both directions (seeds 1798811420473 and 1798811420474, 7,157 payments) ended without a violation. Checkstyle, SpotBugs and ESLint found nothing. `demo.sh`, `demo-failures.sh`, `demo-settlement.sh` and `demo-difference.sh` passed against the applications started as plain processes. A used database of the version before (V30) was backed up, restored, brought to V35 and used again, and its books were right afterwards. The Compose stack, with `demo-incoming.sh` and `demo-instances.sh`, runs in CI.

**Not checked:** the deployment itself. Nothing of this sprint runs online before it is merged, and whether Render passes visitors' addresses on as its documentation says can be seen only there.

**Open risks:** limits are kept in memory, so many addresses together can still be too much for a free server. A bank owes until the cut-off without a limit. The simulated central bank shares Settle's database and its backups. The rest is in [Known gaps](../testing/known-gaps.md).

## Sprint 15

Everything that was unfinished or not connected when the repository was assessed again on 2 January 2027.

| Milestone | Built | Tests |
|---|---|---|
| 1. Accounts ([PR 78](https://github.com/DiMpho-20/settle/pull/78)) | The details of a payment, a statement with balances, search, notes (V36), a new password, details of the profile; a customer may look around the console like a guest ([ADR-0032](../adr/0032-customers-look-around.md)); the API's description open to everybody | `CustomerAccountsTest`, `CustomerBrowserTest` |
| 2. Console ([PR 79](https://github.com/DiMpho-20/settle/pull/79)) | [Overview](../design/operator-console.md#overview), [banks](../design/operator-console.md#banks) with their messages and faults, a bank that is out of order, and in the lab what was expected beside what happened | `ConsoleApiTest`, `ConsoleBrowserTest` |
| 3. Operation ([PR 80](https://github.com/DiMpho-20/settle/pull/80)) | Demo scripts and Prometheus sign in; a metric and a health check for jobs that keep failing | `BackgroundJobsTest`, `FullJourneyBrowserTest`, CI job "Compose stack and demo" |
| 4. Final audit ([PR 81](https://github.com/DiMpho-20/settle/pull/81)) | Accessibility tests, a check that user stories and safeguards still fit the code, a faster overview, [the audit](FINAL_AUDIT.md) | `AccessibilityBrowserTest`, `UserStoriesTest`, `BrowsingLargeDataTest` |

**Results (2 January 2027):** `./mvnw verify` ran 790 tests, all of which passed. The 56 browser tests passed. All 48 safeguards are noticed by a test. The chaos run, the Compose stack with its demos and the scan for known vulnerabilities passed in CI on `e3170ab`. Checkstyle, SpotBugs and ESLint found nothing.

**On the live site:** this sprint is online since the afternoon of 2 January. Signing up, logging in, a payment to the other bank, guest access, every page of the console and a failure in the lab were checked there.

## What is left

[Remaining work](REMAINING_WORK.md) has every item with its priority, its reason and what it needs. First come two settings that only the owner can change: that Render deploys by itself, and the protection of `main`.
