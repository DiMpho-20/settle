# Implementation status

Progress of the [milestones](MILESTONES.md). Only what is in the repository counts as finished, and results are from runs that took place.

| Milestone | Sprint | Status |
|---|---|---|
| 1. Repository audit | 11 | Complete |
| 2. Financial core | 11 | Complete |
| 3. Security and operations | 11 | Complete |
| 4. Evidence | 11 | Complete |
| 5. Several instances | 12 | Not started |
| 6. Guest access | 12 | Not started |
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

**Results (31 December 2026):** RESULTS

**Open risks:** the address used to slow down failed logins comes from the proxy in a deployment, and that has not been tried on the real host. Backups are not encrypted and not scheduled.
