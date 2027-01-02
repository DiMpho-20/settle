# Final audit

| | |
|---|---|
| **Date** | 2 January 2027 |
| **Audited commit** | [`e3170ab`](https://github.com/DiMpho-20/settle/commit/e3170ab) on `main`, and the fixes below that followed it in [PR 81](https://github.com/DiMpho-20/settle/pull/81) |
| **Question** | Can somebody who has never seen Settle use all of it, and is the money right whatever they do? |
| **Answer** | Yes: in the repository, on a local copy and, since the afternoon of 2 January, on the live site ([deployment](#g-deployment)) |
| **Findings** | 0 critical, 1 high, 2 medium, 6 low. All nine are fixed |

The audit starts again from the code, and does not rely on the [audit of 1 January](AUDIT_REMEDIATION.md). Whatever could not be checked says so.

## Findings

| ID | Severity | Finding | Evidence | What was done | Status |
|---|---|---|---|---|---|
| F-01 | High | The live site does not run what is on `main`, and visitors cannot look around as a guest | Its pages are those of `a78da68`, two hours after `e3170ab` had passed every check. `/login/options` answers `"guest":false`, while `render.yaml` says `true` | The owner took over the new settings in Render and deployed `main`. Checked again on the live site at 15:08 the same day | Fixed. Whether later merges arrive by themselves is [R-01](REMAINING_WORK.md#r-01-make-sure-that-render-deploys-by-itself) |
| F-02 | Medium | With the login on, Prometheus got `401` from Settle and the banks, and two demo scripts got `403` | Both targets down, dashboard empty | Both sign in now. CI runs them against a stack with the login on ([PR 80](https://github.com/DiMpho-20/settle/pull/80)) | Fixed |
| F-03 | Medium | The nightly check of the safeguards would have failed: one of its entries no longer fitted the code | "a guest sees who the customers are: the code to change was found 0 times" | Entry corrected. CI now checks on every push that all of them fit | Fixed |
| F-04 | Low | A background job whose every run fails showed only in the log | `BackgroundJobsTest` failed before the change | A metric for the time since the last success, and the health check names the job ([PR 80](https://github.com/DiMpho-20/settle/pull/80)) | Fixed |
| F-05 | Low | The overview read every incoming payment ever made to find what is not settled | Query plan with 60,000 payments | It reads open cycles only (`BrowsingLargeDataTest`) | Fixed |
| F-06 | Low | Three user stories said "Pass" and named tests that had been renamed | Names compared with the code | Corrected. `UserStoriesTest` fails when it happens again | Fixed |
| F-07 | Low | Accessibility had been measured by hand, and nothing would have noticed a step back | No test | `AccessibilityBrowserTest` checks every page at three widths. It found no violation | Fixed |
| F-08 | Low | No single test followed one person through all of Settle | Separate tests for each page | `FullJourneyBrowserTest`, 22 steps at 1280 and 390 pixels | Fixed |
| F-09 | Low | Status, handover and README described the sprint before | Read against the code | Rewritten | Fixed |

What was missing altogether at the start of 2 January, and is built since, is in [Implementation status](IMPLEMENTATION_STATUS.md#sprint-15).

## A. Functional completeness

| Checked | How | Result |
|---|---|---|
| Every link and file that a page names | Script over all pages | None is missing |
| Every form and button | Browser tests, which press each of them | They work, and say what is wrong when something is |
| Placeholders, "to do" and unfinished code | Search through code, pages and scripts | None |
| Whole journeys | `FullJourneyBrowserTest`: homepage, sign-up, login, payment, wrong input, double click, not enough money, incoming payment and its return, settlement, two failures, invariants, logging out | Passed at both widths |

## B. Backend correctness

| Checked | How | Result |
|---|---|---|
| Money is never created, lost or paid twice | 790 tests, most of them on a real PostgreSQL. After each integration test, all [invariants](../architecture/invariants.md) are checked over the whole database | Passed |
| Amounts that make no sense | `-5`, `0`, `0.001`, `1e3`, `NaN`, 21 digits, nothing, an object | Each refused, nothing written |
| One key used by two customers | Sent by both | Two payments, and neither sees the other's answer |
| Crashes, lost answers, two instances | Chaos run in CI on the audited commit, `FailureScenariosTest`, `TwoInstancesTest` | No violation |
| The tests would notice a missing protection | `scripts/check-safeguards.py` takes out 48, one at a time | All 48 were noticed by a test |

## C. Security

Checked on a local copy with the login on.

| Checked | How | Result |
|---|---|---|
| Who may call what | Every endpoint of the API description, called by nobody, a guest, a customer and a bank | As written in [Access](../operations/access.md). Nobody but the operator repairs, settles or changes a bank |
| One person and another's data | A customer and a guest ask for another customer's payment, account, statement, note and a deposit to it | `404`. In the console, others' payments show an amount and "A customer", never a name, number or note |
| Requests from another site | A payment without the CSRF token | `403` |
| Abuse | Repeated sign-ups and logins from one address | `429` after five sign-ups in an hour |
| Management endpoints | `/actuator/env`, `heapdump`, `loggers` and others | Closed. Only health is open |
| Text from people | A note with HTML in it | Shown as text. The pages allow no script of others (`Content-Security-Policy`) |
| Secrets | Search through the whole Git history for keys and passwords | None |
| Known vulnerabilities | CI job "Known vulnerabilities" | Passed. What has no fix yet is in [Dependency security](../testing/dependency-security.md) |

## D. Frontend quality

Eleven pages at 1280 and at 390 pixels, on a local copy:

| Checked | Result |
|---|---|
| Sideways scrolling, or content that is cut off | None |
| Layout shift (0.1 is the limit) | 0.000 on all of them |
| Largest content shown | 28 to 156 ms |
| Errors and warnings in the browser's console | None |
| WCAG 2.2 A and AA, as far as a program can check | No violation at 1440, 768 and 390 pixels |
| Loading, empty and failed states | Covered by `ConsoleBrowserTest` and `CustomerBrowserTest` |

No person with a screen reader has tried the pages, and Safari and Firefox were not tried.

## E. Performance

| Checked | Result |
|---|---|
| Lists and the overview with 60,000 payments | Each uses an index. Lists are read page by page |
| One query for each row of a list | None found. `SettlementTest` and `ConsoleApiTest` count the statements |
| Time for the console's requests | 66 to 75 ms with almost no data, including the check of the operator's password each time |
| Weight of a page | 12 to 48 KB, kept by the browser between visits |

Throughput was measured [before](../design/load-testing.md) and not again.

## F. Engineering quality

| Checked | Result |
|---|---|
| Fresh clone | `./mvnw package` builds all three modules, and leaves the working copy clean |
| Static analysis | Checkstyle, SpotBugs and ESLint find nothing |
| Skipped tests | None |
| Migrations | V1 to V36. None that was released has been changed since. Upgrades of a database in use are tested |
| CI on the audited commit | All jobs passed |
| Documentation | Builds without a warning. Every test it names exists |

## G. Deployment

Three places, checked separately:

| | Local copy | CI (the nearest thing to a staging environment) | Live site |
|---|---|---|---|
| Version | The audited commit | The audited commit | One with the overview, so PR 79 or later. The site does not say which commit it runs |
| Starts, database connected | Yes | Yes, in Compose | Yes, `/actuator/health` is `UP` |
| Sign-up and login | Passed | Passed | Passed |
| Payment to another bank | Passed | Passed | Passed. The bank was asleep, so R50 waited as `UNKNOWN` for 80 seconds and then cleared, once |
| The same request twice | One payment | One payment | One payment |
| What a customer must not open | Refused | Refused | Refused |
| Guest access | Passed | Passed | Passed |
| Overview, banks, failure lab | Passed | Passed | Passed. Stopping the bank in the middle of its answer ended after 3.2 seconds, paid once. All eleven pages opened at 1280 and 390 pixels without an error |
| Backup and restore | Passed (`BackupAndRestoreTest`) | Passed | Not tried on Neon |
| Monitoring | Prometheus saw both targets | Same | Health check only. Nobody is told when it fails |

There is no staging server. The first request to the sleeping live site took a little over two minutes.

## Remaining risks

- The live site runs on free plans. It sleeps, and a flood from many addresses could still stop it. No real money is involved.
- One operator login can do everything, without a second person's approval.
- `main` is not protected on GitHub, so a mistake could reach it without its checks.

Everything else is in [Remaining work](REMAINING_WORK.md).

## Assessment

**Ready as a public demonstration.** **Not meant for real money:** it has no connection to real banks, one operator and no fraud checks, which is the [scope](../project/overview.md) it was built for.
