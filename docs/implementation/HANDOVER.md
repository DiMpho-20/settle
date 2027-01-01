# Handover

Where Settle stands after Sprint 14, for whoever goes on with it.

## State

| | |
|---|---|
| Branch | `sprint-14`, based on `main` at `cf3ba2d`. The state that was tested is its last commit |
| Milestones | 0 to 8 of [Sprint 14](MILESTONES.md#sprint-14-audit-remediation) are complete |
| Findings | 21 of 24 resolved, 2 decided on purpose, 1 blocked ([each one](AUDIT_REMEDIATION.md)) |
| Online | [dm20-settle.onrender.com](https://dm20-settle.onrender.com) runs `main`. Sprint 14 arrives there with its merge |
| Known failures | None |

## Test results

| Check | Command | Result on 1 January 2027 |
|---|---|---|
| Unit, integration and concurrency tests | `./mvnw verify` | 776 of 776 passed |
| Browser tests | `./mvnw -pl settle-core -am test -Pbrowser` | 42 of 42 passed |
| Chaos | `./mvnw -pl settle-core -am test -Pchaos` | 2 runs, 7,157 payments, no violation |
| Safeguards | `scripts/check-safeguards.py` | 45 of 45 noticed |
| Code analysis | `./mvnw verify -Panalysis -DskipTests`, ESLint | Nothing found |
| Documentation | `mkdocs build --strict` | Built without a warning |
| Compose stack, images | CI job "Compose stack and demo" | Not run locally; the pull request runs it |

## What the sprint changed

| Area | Where |
|---|---|
| Migrations | V31 balances kept by the database, V32 lifetime of one payment and lost statements, V33 indexes, V34 returns, V35 central bank. They run by themselves at the next start, also on a database in use |
| Money | `ledger`, `payments`, `incoming/ReturnIncoming`, `settlement`, `centralbank` |
| Access | `security`: `WebSecurity`, `GuestAccounts`, `RequestLimiter`, `LoginThrottle`, `ClientNetwork` |
| Lists | `console`: `PaymentBrowser`, `AccountBook`, `Page` |
| Time | `db/DatabaseClock`, `settlement/SettlementCycles` |
| Pages | `static/console`: new `payments` and `accounts`, and every page on a phone |
| Quality | `.github/lint`, the Maven profile `analysis`, the CI job "Code analysis", new entries in `scripts/check-safeguards.py` |

Decisions: [ADR-0020](../adr/0020-the-database-keeps-the-cached-balances.md) to [ADR-0025](../adr/0025-guests-may-use-money-of-their-own.md).

## Next steps

1. Merge the pull request once its checks pass. Render deploys `main` and migrates the database on Neon.
2. In Render, check that the Blueprint was synced. Otherwise guests stay locked out, because `SETTLE_GUEST_ENABLED` is new.
3. Open the live site, look around as a guest, and run one failure in the lab. After a restart of the free bank, its first statement can be missing. That is [expected](../deployment.md#what-the-free-tier-means-for-settle).
4. Protect `main` and set the website ([steps](../operations/repository-settings.md)).
5. Then choose from [What is left](IMPLEMENTATION_STATUS.md#what-is-left).

To undo the deployment, redeploy the earlier commit in Render **and** restore a backup of the database from before. The older version cannot post to the ledger on a database with V31 or later, because balances are no longer its to write.

**First file to read:** `settle-core/src/main/java/dev/settle/core/settlement/Settlement.java`. It holds the newest rule about money, and how Settle deals with an answer that does not come.
