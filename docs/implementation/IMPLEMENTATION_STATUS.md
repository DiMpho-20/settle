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
| 7. Several banks | 13 | Not started |
| 8. Incoming payments | 13 | Not started |
| 9. Documentation and presentation | after 13 | Not started |
| 10. Release check | after 13 | Not started |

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
