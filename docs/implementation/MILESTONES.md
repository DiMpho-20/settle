# Milestones

What remains between Sprint 10 and a finished project, from the [audit](AUDIT.md). Progress is in [Implementation status](IMPLEMENTATION_STATUS.md). Milestones 1 to 4 are Sprint 11, 5 and 6 are Sprint 12, 7 and 8 are Sprint 13, and 9 and 10 close the project.

Every milestone is **done** when its acceptance criteria are met by tests in the repository, the full test suite passes, the documentation describes what was built and nothing more, and its known limits are written down.

```mermaid
flowchart LR
    M1[1 Audit] --> M2[2 Financial core] --> M5[5 Several instances]
    M1 --> M3[3 Security and operations] --> M6[6 Guest access]
    M1 --> M4[4 Evidence]
    M2 --> M7[7 Several banks] --> M8[8 Incoming payments]
    M5 --> M9[9 Documentation]
    M6 --> M9
    M8 --> M9
    M4 --> M9 --> M10[10 Release check]
```

## 1. Repository audit

- **Objective:** know what is finished, from the code and the tests.
- **Why it matters:** documentation written during a sprint describes intentions as well as results.
- **Scope:** every module, the migrations, the tests, CI, the documentation.
- **Depends on:** nothing.
- **Tasks:** classify each capability; turn each finding into a milestone.
- **Changes:** this folder.
- **Acceptance criteria:** every finding names its consequence and its milestone.
- **Tests:** the full suite on `main`.

## 2. Financial core

- **Objective:** the database itself refuses what the application must never do to a payment, and no message from a bank is lost or misread.
- **Why it matters:** the application is one of several things that write to a database over its life. Migrations and repairs are others.
- **Scope:** payment rows, inbound message ids, the order of statements.
- **Depends on:** 1.
- **Tasks:** trigger on `payment` (V19); message ids kept apart by bank, reused ids raised as conflicts (V20); statements after a refused one are fetched and compared.
- **Changes:** `V19`, `V20`, `StatusReportHandler`, `Reconciliation`, the operator desk.
- **Acceptance criteria:** direct SQL cannot change a payment's amount, parties or final state; a second report under a used id reaches a person; one bad statement does not stop the next.
- **Tests:** `PaymentRowProtectionTest`, `StatusReportTest`, `InboundMessageMigrationTest`, `ReconciliationTest`.

## 3. Security and operations

- **Objective:** actions carry the name of the person who signed in, passwords cannot be guessed quickly, the desk stays fast when it matters, and a backup is known to work.
- **Why it matters:** a backup nobody has restored is a hope.
- **Scope:** login, operator desk, backup and restore. Not: several operators, encryption of backups.
- **Depends on:** 1.
- **Tasks:** operator name from the login; growing pause after failed logins; one query for all open payments (V21); scripts for backup, restore and switching over.
- **Changes:** `security/`, `OperatorConsole`, `scripts/backup.sh`, `scripts/restore.sh`, `scripts/use-restored.sh`, [Backup and restore](../operations/backup-and-restore.md).
- **Acceptance criteria:** the number of queries does not depend on the number of payments; a restored database has every row, the same permissions and triggers, and passes the invariant checks; a damaged file is refused.
- **Tests:** `OperatorLoginTest`, `LoginThrottleTest`, `ConsoleApiTest`, `BackupAndRestoreTest`; the CI job with the Compose stack restores and continues on the restored database.

## 4. Evidence

- **Objective:** show that the tests would notice.
- **Why it matters:** coverage says a line ran. It does not say that anything depends on it.
- **Scope:** the console in a browser, and one test for each safeguard of the money.
- **Depends on:** 1.
- **Tasks:** browser tests; a script that removes one safeguard at a time and requires a failing test.
- **Changes:** `ConsoleBrowserTest`, `scripts/check-safeguards.py`, two CI jobs.
- **Acceptance criteria:** every listed safeguard is noticed; the browser tests cover login, the lab, repairs and settlement.
- **Tests:** the two jobs themselves.

## 5. Several instances

- **Objective:** two or more Settle processes on one database behave like one.
- **Why it matters:** without it, every deployment or crash is an outage, and any hidden reliance on memory stays hidden.
- **Scope:** requests, idempotency, outbox, resolver, settlement, reconciliation, restarts, sessions; password change of the application's role. Not: automatic scaling.
- **Depends on:** 2.
- **Tasks:** list everything kept in memory and justify or move it; run background work from several instances; a Compose profile with two instances behind a proxy; chaos runs with two; role password. Deleting old rows was planned and then [decided against](../testing/known-gaps.md#nothing-is-ever-deleted).
- **Changes:** Compose, configuration, chaos test, a decision record.
- **Acceptance criteria:** simultaneous duplicates sent to different instances make one payment and get the same answer; killing an instance loses nothing; each cycle settles once.
- **Tests:** a test with two real processes on one database; the chaos run with two instances.

## 6. Guest access

- **Objective:** a visitor can look at the system without being able to change it.
- **Why it matters:** a demonstration that needs the operator's password gives away the operator's rights.
- **Scope:** a separate role, switched off by default, what it may see, the console for it.
- **Depends on:** 3.
- **Tasks:** role and login for guests; an allow list of what guests may read; hidden names and messages; console without actions.
- **Changes:** `security/`, the console, the sign-in page.
- **Acceptance criteria:** every request that changes something is refused for a guest, also those added later; without the setting nothing changes; the operator's login is as strong as before.
- **Tests:** allowed and forbidden requests over every endpoint, and the sign-in in a browser.

## 7. Several banks

- **Objective:** several simulated banks with their own behaviour, and no code that knows one of them by name.
- **Why it matters:** routing, settlement per bank and one bank failing while others work cannot be shown with one.
- **Scope:** configuration and profile for each bank, the failure lab for any bank, one bank's failure kept from the others.
- **Depends on:** 2.
- **Tasks:** profiles for the simulator (reliable, slow, rejecting, unavailable); two or more banks in Compose; choice of bank in the lab; statements of an unavailable bank do not delay those of others.
- **Changes:** `participant-simulator`, Compose, the lab, reconciliation.
- **Acceptance criteria:** a payment reaches the bank it names; one bank being down does not delay another's payments or statements; each bank is settled and compared separately.
- **Tests:** end-to-end tests with several banks at once.

## 8. Incoming payments

- **Objective:** other banks can pay Settle's customers.
- **Why it matters:** it is the other half of a payment system, and it turns settlement into real netting.
- **Scope:** receiving, validating, crediting, rejecting, answering, settling and comparing incoming payments.
- **Depends on:** 7.
- **Tasks:** message and endpoint for incoming instructions; one credit for each bank and reference; rejection with a reason; enquiry by the sending bank; netting in both directions; statement lines in both directions; the console; the simulator as a sender with retries.
- **Changes:** a new part of `payments`, settlement, reconciliation, new invariants, a decision record.
- **Acceptance criteria:** repeated and simultaneous instructions credit once; the same reference with other content is refused; the net position of a cycle is what both directions add up to; every incoming payment appears in the bank's statement or raises a difference.
- **Tests:** API, concurrency, crash, reconciliation and browser tests; the chaos run pays in both directions.

## 9. Documentation and presentation

- **Objective:** another engineer can run, understand and question the system without its author.
- **Depends on:** 5, 6, 8.
- **Tasks:** README, architecture, API, operations and testing pages; presentation; interview questions answered from the code.
- **Acceptance criteria:** every command in the README was run; no page describes something that does not exist.
- **Tests:** strict build of the site; the demo scripts in CI.

## 10. Release check

- **Objective:** an independent look at the whole.
- **Depends on:** 9.
- **Tasks:** review as a stranger to the code would; fix what is required; list the rest honestly.
- **Acceptance criteria:** full suite, browser tests, chaos runs, safeguard check and Compose demo pass on the final commit.

## Sprint 14: audit remediation

What the [audit of 1 January 2027](AUDIT_REMEDIATION.md) found, and the functions that were still missing. The numbering starts again, because the audit's findings refer to it.

| Milestone | Scope | Accepted when |
|---|---|---|
| 0. Assessment | Starting point, tracking pages | Every finding has a row, a milestone and a status |
| 1. Money cannot be created or altered by mistake | A-01, A-02, A-08, A-18, A-24 | The invariants hold after refused requests, repeats and direct SQL with the application's role |
| 2. The failure lab finishes | A-03, A-04 | Every scenario ends with the timings of the live site, or says why it cannot |
| 3. Access | A-05, A-09, A-11, A-12, A-14 | A guest can try the demonstration and change nothing that matters; one visitor cannot use up the site |
| 4. Payments and accounts | A-10, A-15, A-23, payment form, returns | Every payment can be found, listed by page, made in the browser, and an incoming one returned |
| 5. Console | A-06, A-07, A-19, payment pages | Usable at 390 pixels, layout shift below 0.1 |
| 6. Settlement | A-16, A-17, simulated central bank, restore | A settlement instruction can be confirmed, refused or lost, and the books follow |
| 7. Quality and documents | A-13, A-20, A-21, A-22 | Checks run in CI, and the documents match the code |
| 8. Verification | Everything | The whole suite, browser tests, chaos runs, safeguards and measurements pass |

All of them are complete.

## Sprint 15: completion

What a stranger would still have missed after Sprint 14.

| Milestone | Scope | Accepted when | Pull request |
|---|---|---|---|
| 1. Accounts | A customer's payment with everything that happened to it, statement, search, notes, new password, a look around the console | A customer finds every payment again, and never another person's | [77](https://github.com/DiMpho-20/settle/pull/77), [78](https://github.com/DiMpho-20/settle/pull/78) |
| 2. Console | Overview, page for the banks, taking a bank out of order, what a failure should do and what it did | One page says whether all is well, and leads to what is not | [79](https://github.com/DiMpho-20/settle/pull/79) |
| 3. Operation | Demo scripts and monitoring with the login on, jobs that fail every time, one test for the whole journey | The scripts pass against a stack with the login on, and the journey passes on a desktop and a phone | [80](https://github.com/DiMpho-20/settle/pull/80) |
| 4. Final audit | [Audit](FINAL_AUDIT.md), [remaining work](REMAINING_WORK.md), these pages | Every finding is fixed, or written down with what it needs | [81](https://github.com/DiMpho-20/settle/pull/81) |

All milestones are complete. What is left is in [Remaining work](REMAINING_WORK.md), and where to go on is in [Handover](HANDOVER.md).
