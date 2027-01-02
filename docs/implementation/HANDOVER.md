# Handover

Where Settle stands on 2 January 2027, for whoever goes on with it.

## State

| | |
|---|---|
| Branch | `main`. All work is merged, with [PR 81](https://github.com/DiMpho-20/settle/pull/81) as the last of this sprint |
| Milestones | All of Sprints 11 to 15 are complete ([list](MILESTONES.md)) |
| Findings | [Final audit](FINAL_AUDIT.md): 8 of 9 fixed, 1 needs the owner's Render account. [Audit of 1 January](AUDIT_REMEDIATION.md): 21 of 24 resolved, 2 decided on purpose, 1 needs the owner's GitHub settings |
| Online | [dm20-settle.onrender.com](https://dm20-settle.onrender.com) works, with the version `a78da68` of 1 January |
| Known failures | None |

## Test results

| Check | Command | Result on 2 January 2027 |
|---|---|---|
| Unit, integration and concurrency tests | `./mvnw verify` | 790 of 790 passed |
| Browser tests | `./mvnw -pl settle-core -am test -Pbrowser` | 56 of 56 passed |
| Chaos | CI job "Chaos run" | Passed on `e3170ab` |
| Safeguards | `scripts/check-safeguards.py` | 48 of 48 noticed |
| Code analysis | `./mvnw verify -Panalysis -DskipTests`, ESLint | Nothing found |
| Documentation | `mkdocs build --strict` | Built without a warning |
| Compose stack, demos, monitoring | CI job "Compose stack and demo" | Passed on `e3170ab` |

## What Sprint 15 changed

| Area | Where |
|---|---|
| Migration | V36, notes of customers. It runs by itself at the next start. The next free number is V37 |
| Accounts | `api/MyAccountController`, `console/CustomerStatement`, `static/account` |
| Console | `console/OverviewConsole`, `api/OverviewController`, `static/console/overview` and `banks` |
| Simulated bank | `recoverAfterMillis`, and `/about` with its profile |
| Operation | `scripts/login.sh`, `monitoring/prometheus.yml`, `jobs/JobScheduler` |
| Tests | `FullJourneyBrowserTest`, `AccessibilityBrowserTest`, `UserStoriesTest`, `scripts/check-safeguards.py --list` |

Decisions: [ADR-0032](../adr/0032-customers-look-around.md).

## Next steps

1. In Render, take the new settings and deploy the latest commit ([R-01](REMAINING_WORK.md#r-01-bring-the-live-site-up-to-date)). Then open the site, look around as a guest, and run one failure in the lab. After a restart of the free bank, its first statement can be missing. That is [expected](../deployment.md#what-the-free-tier-means-for-settle).
2. Protect `main` and set the website ([R-02](REMAINING_WORK.md#r-02-protect-main)).
3. Then choose from [Remaining work](REMAINING_WORK.md).

To undo the deployment, redeploy the earlier commit in Render. V36 only adds a table and one permission, so the version of 1 January should run on it, which nobody has tried. A version from before Sprint 14 does not, because balances are no longer its to write. It needs a backup of the database from that time as well.

**First file to read:** `settle-core/src/main/java/dev/settle/core/settlement/Settlement.java`. It holds the newest rule about money, and how Settle deals with an answer that does not come.
