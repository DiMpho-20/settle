# Audit remediation

The audit of 1 January 2027 examined commit `19a549e`, the version that was online that day, and recorded 24 findings. This page says what was done about each one. The milestones it refers to are in [Milestones](MILESTONES.md#sprint-14-audit-remediation), and the results of the test runs are in [Implementation status](IMPLEMENTATION_STATUS.md#sprint-14).

The statuses mean:

- **Verified:** built, and a test in this repository or a recorded measurement shows that it works.
- **Built:** in the repository, but something about it could not be checked. The row says what.
- **Open:** not done yet.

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
| A-08 | Medium | Zero deposits, currencies without amounts and empty names were accepted or ended in an error `500` | `Requests`, `SimulationController` | Checked before anything is written, with `400` for a value that cannot be read and `422` for one that cannot be accepted | `DepositApiTest` | Verified |
| A-18 | Low | The application's database role could write a balance, or create a payment in a final state | V31, `Ledger` | Balances change only through postings ([ADR-0020](../adr/0020-the-database-keeps-the-cached-balances.md)), and a payment starts as `RECEIVED` | `BalanceProtectionTest`, also on a database in use | Verified |
| A-24 | Low | Login attempts sent at the same moment were counted too late | `LoginThrottle`, `LoginThrottleFilter` | An attempt takes a place before its password is looked at | `LoginThrottleTest`, `OperatorLoginTest` | Verified |
