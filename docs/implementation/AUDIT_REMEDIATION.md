# Audit remediation

**Result:** 21 findings are resolved. Two were decided on purpose (A-11 in part, A-22), and one needs the owner of the repository (A-12).

The audit of 1 January 2027 examined commit `19a549e`, the version that was online that day, and recorded 24 findings. This page says what was done about each one. What came after it is in the [final audit](FINAL_AUDIT.md) of 2 January. The milestones it refers to are in [Milestones](MILESTONES.md#sprint-14-audit-remediation), and the results of the test runs are in [Implementation status](IMPLEMENTATION_STATUS.md#sprint-14).

The statuses mean:

- **Verified:** built, and a test in this repository or a recorded measurement shows that it works.
- **Built:** in the repository, but something about it could not be checked. The row says what.
- **Blocked:** cannot be done from the repository. The row says by whom it can.
- **Decided:** left as it is on purpose, with the reason.

## Initial assessment

| Question | Answer |
|---|---|
| Starting point | `main` at `19a549e`, all five CI jobs green, 626 tests and 13 browser tests passing |
| Findings already fixed there | None |
| Outstanding | A-01 to A-24: no critical, 3 high, 9 medium, 12 low |
| Missing functions | Lists of payments and account statements, a page to make an ordinary payment, a way to return an incoming payment, a simulated central bank. The homepage and the new sign-in page are separate work |
| What could break | Callers of the deposit endpoint need an `Idempotency-Key` now. The trigger that keeps balances replaces an update in the ledger. Both are covered by the whole suite, and V31 is also tested on a database that is in use |
| Order | Money first (Milestone 1), then what visitors see fail (2), access (3), functions (4), the console (5), settlement and cost (6), quality and documents (7), and the whole check (8) |

## Findings

| ID | Severity | Finding | Components | What was done | Tests | Status |
|---|---|---|---|---|---|---|
| A-01 | High | Synthetic deposits were accepted for Settle's internal accounts | `SimulationController` | Only customer accounts take deposits. Anything else gets `422` and nothing is posted | `DepositApiTest` | Verified |
| A-02 | High | A repeated deposit was credited again | `SimulationController`, `IdempotencyService` | `Idempotency-Key` is required and handled in the deposit's transaction, by the same service as payments | `DepositApiTest` (repeat, 20 at once, other content, lost answer) | Verified |
| A-03 | High | The failure lab reported a failure after 150 seconds, while the live site lets an instruction live for three minutes | `lab.js`, `FailureLab`, V32 | A run carries its own lifetime of at most 20 seconds, and the server says how long it can take. Without an outcome the page says so and explains what Settle does | `FailureLabTest` with the live timings, `ConsoleBrowserTest` | Verified |
| A-04 | Medium | After a crash, a bank without a journal had forgotten what it paid, and Settle refunded | `FailureLab`, `SimulatedBank`, `Reconciliation` | The crash is offered only for a bank with a journal, and the page gives the reason. A statement that the bank lost is recorded as lost, not as missing payments ([ADR-0021](../adr/0021-a-lab-run-breaks-one-payment.md)) | `FailureLabTest`, `ConsoleBrowserTest`, `SimulatedBankHttpTest` | Verified |
| A-05 | Medium | The README said that Settle is not deployed, and a visitor could not see anything without the operator's password | README, `render.yaml` | The README links the live demo and says who can use what. Guests are let in by the Blueprint ([ADR-0025](../adr/0025-guests-may-use-money-of-their-own.md)) | `GuestAccessTest`, `ConsoleBrowserTest` | Built. On 2 January the live site did not let guests in yet ([F-01](FINAL_AUDIT.md#findings)) |
| A-06 | Medium | The console could hardly be used on a phone | `console.css`, all pages | One column, a menu bar, rows instead of wide tables, details in place of the list | `ConsoleBrowserTest` at 390 pixels | Verified |
| A-07 | Medium | Content moved while pages loaded: layout shift of 0.58, 0.57 and 0.24, where 0.1 is the limit | All pages | Pages keep the room for what they load, and the font is requested with the page ([measurements](../design/operator-console.md#speed-and-layout)) | `ConsoleBrowserTest` measures the shift | Verified |
| A-08 | Medium | Zero deposits, currencies without amounts and empty names were accepted or ended in an error `500` | `Requests`, `SimulationController` | Checked before anything is written, with `400` for a value that cannot be read and `422` for one that cannot be accepted | `DepositApiTest` | Verified |
| A-09 | Medium | Nothing limited how fast one visitor could ask | `RequestLimitFilter`, `RequestLimiter` | [Limits for each address](../operations/access.md#limits-for-each-address), with the address read safely behind the proxies | `RequestLimiterTest`, `RequestLimitTest`, `OperatorLoginTest` | Verified; that Render passes addresses on as documented can be seen only there |
| A-10 | Medium | No way to list payments or see an account's statement | `PaymentBrowser`, `AccountBook`, V33, pages for payments and accounts | Lists with filters and pages that go on from the last row; statements with the balance after each movement | `PaymentBrowsingTest`, `BrowsingLargeDataTest`, `ConsoleBrowserTest` | Verified |
| A-11 | Medium | One operator login can do everything, without a second approval | `WebSecurity`, [Access](../operations/access.md) | Who may do what is listed and tested for every endpoint. A second approval needs a second identity, which one configured login cannot give ([ADR-0025](../adr/0025-guests-may-use-money-of-their-own.md)) | `GuestAccessTest` | Decided: one operator; the rest verified |
| A-12 | Medium | `main` is not protected, and the repository names no website | GitHub settings | The settings are written down step by step in [Repository settings](../operations/repository-settings.md) | | Blocked: only the owner can change them. Still so on 2 January ([R-02](REMAINING_WORK.md#r-02-protect-main)) |
| A-13 | Low | No linter, formatter or static analysis | `.github/lint`, `pom.xml`, CI | Checkstyle, SpotBugs and ESLint fail the build. What they found was fixed; each exception has its reason | CI job "Code analysis" | Verified |
| A-14 | Low | Browsers loaded every file again on every visit | `StaticFiles` | Files have a fingerprint of their content, and fonts and pictures are kept for 30 days | `OperatorLoginTest` | Verified |
| A-15 | Low | Some lists asked the database once for every row | `SettlementController`, `PaymentRepairs` | One query for each list, however long it is | `SettlementTest`, `ConsoleApiTest` count the statements | Verified |
| A-16 | Low | The failure lab checked the whole database after each run | `InvariantChecker`, `FailureLab` | Only the run's own payment: 16 ms instead of 342 ms with 60,000 payments | `BrowsingLargeDataTest`, `InvariantCheckerTest` | Verified |
| A-17 | Low | Instances went by the clocks of their own machines | `DatabaseClock`, `SettlementCycles` | All go by the database's clock, and a payment never joins a closed cycle ([ADR-0024](../adr/0024-the-database-tells-the-time.md)) | `DatabaseClockTest`, `CentralBankTest` | Verified |
| A-18 | Low | The application's database role could write a balance, or create a payment in a final state | V31, `Ledger` | Balances change only through postings ([ADR-0020](../adr/0020-the-database-keeps-the-cached-balances.md)), and a payment starts as `RECEIVED` | `BalanceProtectionTest`, also on a database in use | Verified |
| A-19 | Low | The desk stayed on "Loading" when its first request failed; an empty login said the password was wrong; finished payments looked out of order | `desk.js`, `login.js`, `payment.js` | The page says what is wrong and tries again; an empty field is named; the list has headings and shows the time it is ordered by | `ConsoleBrowserTest`, `ConsoleApiTest` | Verified |
| A-20 | Low | Numbers in the documents were out of date | README, this folder | Corrected from the last full run | | Verified |
| A-21 | Low | The API description had no title, and some errors lacked a type or had a confusing text | `ApiDescription`, `ApiExceptionHandler`, `Requests` | Every request is described; a request without a description fails a test | `PaymentApiTest` | Verified |
| A-22 | Low | Two web filters exist twice, in Settle and in the bank | `RequestSizeFilter`, `CorrelationIdFilter` | Kept apart, because the two programs stand for two organisations ([why](../testing/known-gaps.md#the-same-filters-in-settle-and-in-the-bank)) | Each has its own | Decided |
| A-23 | Low | Seven foreign keys had no index | V33 | All seven have one, two of them from V30 | `BrowsingLargeDataTest` checks that lists use theirs | Verified |
| A-24 | Low | Login attempts sent at the same moment were counted too late | `LoginThrottle`, `LoginThrottleFilter` | An attempt takes a place before its password is looked at | `LoginThrottleTest`, `OperatorLoginTest` | Verified |

## Functions that were missing

| Function | Built | Tests | Status |
|---|---|---|---|
| Making a payment in the browser | Form with confirmation, one key until there is an answer, and the outcome as it happens | `ConsoleBrowserTest` | Verified |
| Returning an incoming payment | V34, `ReturnIncoming` ([ADR-0022](../adr/0022-a-return-is-a-payment.md)) | `ReturnIncomingTest` | Verified |
| A central bank that confirms settlement | V35, `centralbank` ([ADR-0023](../adr/0023-settled-when-the-central-bank-says-so.md)) | `CentralBankTest` | Verified |
| Restoring a backup of an older version | `restore.sh` upgrades the copy before it is checked | `BackupAndRestoreTest`, `InvariantCheckCommandTest` | Verified |
