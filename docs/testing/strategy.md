# Testing strategy

Testing is the centre of Settle. The goal is not coverage for its own sake but **evidence** that each invariant in [the invariants specification](../architecture/invariants.md) holds, including under concurrency and injected failure.

## Principles

1. **Every invariant has a test that would catch its violation.** The invariant-to-test mapping is kept in the table below and updated with each phase.
2. **Show the naive version failing.** For concurrent transfers (L4, L6) a deliberately naive implementation lives in the test sources only, and the same tests run against it to show that they detect the bug. For the other invariants, tests break the rule directly, for example with SQL that goes past the application.
3. **Real PostgreSQL, never an in-memory substitute.** Locking, isolation and constraint behaviour are the subject; H2 or mocks would hide them. Integration tests use Testcontainers.
4. **Reproducible randomness.** Every property-based and chaos run prints its seed; any failure can be replayed from the seed.
5. **The invariant checker runs after every integration, property and chaos test.**

## Test layers

| Layer | What it covers | Tools | Runs in CI |
|---|---|---|---|
| Unit | Money arithmetic, sign conventions, state machine transitions, fingerprinting, routing, matching rules | JUnit 6, AssertJ | Every push |
| Integration | Repositories, constraints and triggers, ledger posting, outbox writes, migrations | Testcontainers PostgreSQL | Every push |
| API | HTTP contracts, idempotency headers, error responses | HTTP client against a running app | Every push |
| Concurrency | Many threads posting to the same hot accounts; concurrent duplicate requests; deadlock and serialization-failure retries | `ExecutorService`, `CountDownLatch`, Testcontainers | Every push |
| Several instances | Two real processes on one database: duplicates, competing payments, a kill in the middle, shared sessions (`TwoInstancesTest`, `SharedSessionTest`) | Real processes, one PostgreSQL | Every push |
| Access | Every endpoint of the application as a stranger, a guest and the operator; what a guest's answers leave out (`OperatorLoginTest`, `GuestAccessTest`) | HTTP client, list of endpoints from the running application | Every push |
| State machine / property | Random sequences of commands and participant responses (including duplicates and reordering) checked against a simple model | Seeded `Random`, checked against a model or an honest bank | Every push |
| Contract | Message shapes exchanged with simulated banks | Every message is written and read back, and its field names are compared (`MessageContractTest`) | Every push |
| Chaos / fault injection | Crashes between steps, killed simulator processes, dropped DB connections, network latency and partitions | Fault points, real processes, a proxy that breaks connections | Two short runs on every push; ten longer ones nightly |
| Reconciliation | Statements with missing, extra, duplicated and mismatched lines | Generated statements | Every push |
| Regression | A test for every bug found, next to the tests of the same feature | JUnit | Every push |
| Code analysis | Format, and likely mistakes in Java and in the pages' JavaScript | Checkstyle, SpotBugs, ESLint (`./mvnw verify -Panalysis -DskipTests`) | Every push |
| Browser | The console as a person uses it: login, guest, payments, accounts, failure lab, repairs, settlement, phone width, one whole journey, and accessibility | Playwright with an installed Chrome (`-Pbrowser`) | Every push |
| Safeguards | Each listed protection is taken out of a copy of the code, and a test has to fail | `scripts/check-safeguards.py` | Nightly |
| Compose stack | The images build, the stack starts, `scripts/demo.sh` gets the expected results, the invariant checker finds nothing, and a backup is restored and used, and two instances survive the kill of one | Docker Compose | Every push |
| Dependencies | Published vulnerabilities in libraries and images | OSV-Scanner ([scope and results](dependency-security.md)) | Weekly, and when a dependency changes |
| Load | Throughput and latency percentiles under concurrent load | k6 ([method and results](../design/load-testing.md)) | On demand; results published with hardware |

## Failure scenarios with a real participant

`FailureScenariosTest` runs Settle and the simulated bank as two applications over HTTP, tells the bank which fault to commit and compares both sides afterwards: Settle's entries and balances, and what the bank actually credited. The [failure lab](../design/operator-console.md#failure-lab) shows seven of these failures in the browser, and the [page for incoming payments](../design/incoming-payments.md#trying-it) six more. `SeveralBanksTest` runs three banks with different behaviour at once. Tests of deadlines use a clock they can move (`MutableClock`), so only the end-to-end tests wait for real time.

## Fault injection inside Settle

Business steps call named **fault points** (`FaultPoints`, for example `AFTER_ACCEPT_COMMIT`). In production they do nothing. In tests, `SimulatedCrashes` makes one stop its thread with an error that no application code handles, so open transactions roll back and nothing later runs, as in a crash. This makes "crash between step A and step B" a precise, repeatable test rather than a hope.

## Chaos runs

Two Settles on one database and the simulated bank run as separate processes while a seeded schedule kills them, breaks their connections and makes the bank misbehave under a steady stream of payments. Afterwards the invariants, what clients were told and what the bank credited must agree. Method, options and limits: [chaos-testing.md](../design/chaos-testing.md).

## Required failure scenarios

| Scenario | Expected outcome | Invariants |
|---|---|---|
| 50 concurrent transfers draining one account | No lost updates; final balance correct; never below floor | L4, L6 |
| Opposite-direction transfers between two accounts at once | No deadlock (lock ordering) or deadlock retried successfully | L4, L6 |
| Same request sent twice sequentially | Second returns identical response; one payment, one entry | P1, P2 |
| Same request sent twice concurrently | One proceeds; other gets "in progress" then the stored result | P2 |
| First payments in a new currency at the same moment | All accepted; one internal account | M1 |
| Same key, different body | Rejected with a clear error | P2 |
| Crash after ledger commit, before message send | Outbox delivers after restart; exactly one instruction effect | M1, P1, V2 |
| Crash after the bank answered, before that is recorded | Sent again under the same message id; one effect | M1, P1 |
| Crash while applying a status report | Rolled back; the redelivery applies it once | M2, P1 |
| Instruction lost, then resent | `UNKNOWN` → `CLEARED`; paid once | M1, P1, P5 |
| Bank unreachable until the instruction expires | Dead letter; never sent after expiry | V2, P5 |
| Several relays at once | Each event sent once | M1 |
| Same request to two instances at once | One payment; both give the same answer | P1, P2 |
| An instance is killed while both take payments | The other finishes its work; every payment settles once | M1, P1, V1 |
| Bank sends its headers and part of its answer, then stalls | `TIMEOUT` and `UNKNOWN` within the request timeout; no refund, whatever the status said; the connection is closed | P5, V1, V2 |
| Bank sends more than the size limit | `TOO_LARGE` and `UNKNOWN`; no refund, whatever the status said; the connection is closed | P5, V1 |
| Many refunds to one locked customer | They fail within seconds and are made once later; other customers' payments go on | P1, P4 |
| The in-transit account stays locked while payments and bank reports pile up | They get `503` within seconds and succeed once when repeated; payments between customers go on | P1, P2 |
| Every call to a bank is stuck | Cycles still settle; enquiries and statements do not wait for each other | V3 |
| Operator refunds while the instruction can still arrive | Refused | P5 |
| Crash before commit | No trace; client retry succeeds once | P1, P2 |
| Participant timeout, payment actually succeeded | `UNKNOWN` → enquiry → `CLEARED`; no reversal | P1, P3, V1 |
| Participant timeout, payment never arrived | `UNKNOWN` → enquiry after expiry → `REVERSED`; customer refunded exactly once | P1, P4, P5, V1 |
| Instruction arrives after an enquiry said it had not | Not refunded early; `CLEARED` when it is processed | P1, P5 |
| Instruction arrives after the refund | Refused by the participant as expired; no credit | P1, P5 |
| Participant crashes before or after crediting | `UNKNOWN` until it recovers, then the true outcome | P1, P5, V1 |
| Duplicate status report | Second has no effect | M2, P1 |
| Rejection arrives after acceptance (reordered) | Terminal state kept; recorded as `CONFLICT` and shown to operators | P3 |
| Serialization failure under SERIALIZABLE | Retried with backoff; succeeds or fails cleanly | L1–L6 |
| Database connection dropped mid-transaction | Transaction rolled back; retry is idempotent | P1, M1 |
| Payment cleared one millisecond, or one nanosecond, either side of cut-off | Falls in exactly one, correct cycle | S3 |
| Payment still committing when its cycle settles | Settlement waits and includes it | S1, S3 |
| Settlement job run twice, or by eight workers at once | One entry; later runs post nothing | S2 |
| Crash while settling or reconciling | Rolled back; the next run does it once | S2, V3 |
| Statement missing a line, or with an extra, repeated or altered one | Exception raised with rule and reason; ledger unchanged | V3 |
| Bank and Settle book a payment in different cycles | Matched, or explained by the next statement | V3 |
| Statement that does not add up, covers the wrong period, is too large or reuses an id | Refused whole, shown to operators and asked for again; later ones are still compared | V3 |
| Status report under a used id, with other content | Nothing changes; a person sees it | M2 |
| Database restored from a backup | Every row, permission and trigger is there and the books are correct | L1–S3 |
| A bank's message arrives twice, in copies at once, or at two instances | Credited once; every copy gets the same answer | I1 |
| A bank sends the same reference in a new message | Rejected as a duplicate, naming the first message | I1 |
| Settle's answer to a bank is lost, or Settle dies before or after the commit | The repeated message gets the outcome; credited once | I1, I2 |
| A bank asks after the expiry while its message is being credited | The answer waits for the outcome and says "credited" | I1 |
| A bank reports or sends in the name of another | Refused | P5, I1 |
| One of several banks is down, or has a long queue | Payments, enquiries and statements of the others go on | V1, V3 |
| Both directions in one cycle, also with the bank owing more | One entry for the difference; both accounts are empty afterwards | S1, S2 |
| Thousands of requests at once while the database is away | Refused, and the process answers again afterwards | V1 |
| Attempt to update or delete a posting, or to add one to a committed entry | Rejected by the database | L3 |
| Clearing and reversing one payment, one after the other or at once | The second is rejected by the database | P1 |
| Upgrading a database that is in use | History unchanged; stops by name at a payment that breaks a new rule | L3, P1, P2 |

## Invariant-to-test mapping

Maintained here as tests are written. Every row must link at least one test before its phase is considered done.

| Invariant | Tests |
|---|---|
| L1 | `BalancedEntryConstraintTest`, `JournalEntryRequestTest`, `InvariantCheckerTest` |
| L2 | `SingleCurrencyConstraintTest`, `LedgerTest`, `InvariantCheckerTest` |
| L3 | `AppendOnlyLedgerTest`, `LedgerRulesMigrationTest` |
| L4, L5 | `CachedBalancePropertyTest`, `LedgerTest`, `InvariantCheckerTest`; checker runs after every integration test |
| L6 | `HotAccountConcurrencyTest`, `LedgerTest`, `InvariantCheckerTest` |
| L4, L6 under concurrency | `HotAccountConcurrencyTest` (naive implementation fails), `OppositeDirectionConcurrencyTest`, `TransactionRunnerTest` |
| P1 | `PaymentServiceTest` (one entry per payment and type, enforced by a unique index), `ClearedOrReversedConstraintTest`, `IdempotencyApiTest`, `StatusReportTest` (redelivered and concurrent duplicate reports), `InvariantCheckerTest`; checker runs after every integration test |
| P2 | `IdempotencyApiTest`, `ConcurrentDuplicateRequestTest`, `LockContentionTest` (payments turned away while a row is locked are made once when repeated), `SubmitPaymentTest` (random text never gives two requests one fingerprint) |
| P3 | `PaymentRowProtectionTest` (the database refuses the same transitions), `PaymentStateTest`, `MessageOrderPropertyTest` (random event orders against a model), `InvariantCheckerTest` (illegal, missing and inconsistent transitions); checker runs after every integration test |
| P4 | `StatusReportTest`, `EndToEndTest` (settle-core and the simulator over HTTP), `InvariantCheckerTest` (state vs entries, entry amounts and accounts, money in transit, orphan entries); checker runs after every integration test |
| P5 | `UnknownOutcomeTest`, `PaymentLifecyclePropertyTest`, `MessageOrderPropertyTest`, `FailureScenariosTest`, `DeliveryRetryTest` (operator decisions), `InvariantCheckerTest`; checker runs after every integration test |
| M2 | `StatusReportTest` (each inbound report applied at most once, by message id), `CrashBetweenStepsTest`, `InvariantCheckerTest`, `SimulatedBankHttpTest` (participant side) |
| M1 | `CrashBetweenStepsTest`, `DeliveryRetryTest` (database refuses an accepted payment without an event), `InvariantCheckerTest`; checker runs after every integration test |
| I1, I2, I3 | `ReceiveInstructionTest`, `IncomingPaymentRowProtectionTest`, `TwoInstancesTest`, `InvariantCheckerTest`, `ChaosTest`; checker runs after every integration test |
| I4 | `ReturnIncomingTest`, `InvariantCheckerTest` |
| All of the above together | `ChaosTest` |
| S1, S2 | `SettlementTest`, `InvariantCheckerTest`; checker runs after every integration test |
| S3 | `CutOffsTest`, `SettlementTest`, `SettlementMigrationTest`, `InvariantCheckerTest`; checker runs after every integration test |
| S4 | `CentralBankTest` (refusal, silence, lost answer, crash between the two books, several instances), `InvariantCheckerTest` |
| V3 | `StatementMatcherTest` (random damage to a correct statement is found exactly), `ReconciliationTest`, `SettlementEndToEndTest` (the bank's own statements over HTTP), `StalledBankTest` (cycles settle while calls to the bank hang), `InvariantCheckerTest`, `ChaosTest` |
| V1 | `FailureScenariosTest` (payments reach a final state once the bank recovers), `OffUsRoutingTest` (a call ends even if the bank stops halfway through its answer), `PaymentLifecyclePropertyTest`, `ChaosTest` |
| V2 | `DeliveryRetryTest` (every event ends delivered or as a dead letter operators can see), `PaymentLifecyclePropertyTest`, `ChaosTest` |
| O1 | `TraceabilityTest` (every log line about a payment, in both applications, carries its correlation id, and all its spans are one trace, also when another process takes over after a crash) |
