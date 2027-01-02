# Remaining work

What is not done after the [final audit](FINAL_AUDIT.md) of 2 January 2027. Every item was found in the code, the tests or the live site.

| Priority | Meaning | Items |
|---|---|---|
| P0 | Blocks the release | R-01 |
| P1 | Important | R-02 |
| P2 | Improvement | R-03 to R-09 |
| P3 | Optional | R-10 to R-16 |

## P0

### R-01 Bring the live site up to date

- **What:** [dm20-settle.onrender.com](https://dm20-settle.onrender.com) runs the version of 1 January and does not let guests in.
- **Why it remains:** Render has neither deployed the later merges nor taken the new variables of the Blueprint. Both are settings in the owner's account.
- **Impact:** visitors have to sign up before they see anything, and cannot open the console or the failure lab.
- **Where:** `render.yaml`, the Render dashboard.
- **Needed:** sync the Blueprint, or set the variables that are missing by hand, with the values in `render.yaml`. Set **Auto-Deploy** to **After CI Checks Pass** on both services, and deploy the latest commit ([steps](../deployment.md#first-deployment)).
- **Owner must act:** yes.

## P1

### R-02 Protect `main`

- **What:** GitHub accepts a push to `main` without its checks. The repository also names no website.
- **Why it remains:** only the owner can change these settings.
- **Impact:** a mistake can reach `main`, and from there the live site.
- **Where:** GitHub, Settings.
- **Needed:** the [written steps](../operations/repository-settings.md), about five minutes.
- **Owner must act:** yes.

## P2

### R-03 Reset a forgotten password

- **What:** a customer who forgets their password cannot get back in.
- **Why it remains:** Settle sends no email. That needs a mail service and a sender's address.
- **Impact:** they have to sign up again with another address. Only pretend money is lost.
- **Where:** `customers/`, `api/SignUpController`, `static/console/login.html`.
- **Needed:** a mail provider, links that work once and expire, and a test for each.
- **Owner must act:** yes, to choose and pay for a mail service.

### R-04 Several operators and a second approval

- **What:** there is one operator login, and it can do everything alone.
- **Why it remains:** the login comes from the configuration, which holds one ([ADR-0025](../adr/0025-guests-may-use-money-of-their-own.md)).
- **Impact:** none for a demonstration. A real bank would not accept it.
- **Where:** `security/WebSecurity`, `payments/PaymentRepairs`, `incoming/ReturnIncoming`.
- **Needed:** operators in the database with roles, and repairs that wait for a second person.
- **Owner must act:** no.

### R-05 A limit on what a bank may owe

- **What:** Settle credits an incoming payment at once, and the bank pays at the cut-off. Nothing limits the sum until then.
- **Why it remains:** it is a rule of its own, with a decision about what happens at the limit.
- **Impact:** in a real system, a bank that fails before the cut-off would leave the loss with Settle.
- **Where:** `incoming/ReceiveInstruction`, `settlement/`.
- **Needed:** a cap for each bank, a reason code for rejections, and a test with simultaneous payments at the limit.
- **Owner must act:** no.

### R-06 Scheduled and encrypted backups

- **What:** `scripts/backup.sh` works, but nobody runs it by itself, and its file is not encrypted.
- **Why it remains:** it needs a place to keep the files, and a key that is not in the repository.
- **Impact:** for the live site, only what Neon's free plan keeps can be restored.
- **Where:** `scripts/backup.sh`, [Backup and restore](../operations/backup-and-restore.md).
- **Needed:** storage, a key, and a scheduled job that also restores the file to try it.
- **Owner must act:** yes, to choose the storage.

### R-07 Upgrade without a stop

- **What:** the migrations have not been tested with an older version still running.
- **Why it remains:** the free plan runs one instance, which stops for an upgrade anyway.
- **Impact:** a few minutes without the site for each deployment.
- **Where:** `db/migration`, `TwoInstancesTest`.
- **Needed:** a test with two versions on one database, and migrations in two steps where it fails.
- **Owner must act:** no.

### R-08 An alarm when the live site is down

- **What:** nobody is told when the health check fails, and no alerts are configured.
- **Why it remains:** it needs an outside service, and one that asks every few minutes would keep the free server awake and use up its hours.
- **Impact:** a failure is noticed by the next visitor.
- **Where:** `monitoring/`, `/actuator/health`.
- **Needed:** Render's own failure notifications, or an outside monitor with a paid plan.
- **Owner must act:** yes.

### R-09 Move the documentation to a supported generator

- **What:** Material for MkDocs, which builds the documentation site, [ends on 5 May 2027](https://github.com/squidfunk/mkdocs-material).
- **Why it remains:** it works and is supported until then.
- **Impact:** no fixes after that date. The published pages stay as they are.
- **Where:** `mkdocs.yml`, `requirements.txt`, `netlify.toml`, CI.
- **Needed:** try its successor, [Zensical](https://zensical.org), which reads the same `mkdocs.yml`.
- **Owner must act:** no.

## P3

| ID | What and why it remains | Impact | Where | Needed | Owner |
|---|---|---|---|---|---|
| R-10 | The limits for each address are in the memory of one process ([why](../testing/known-gaps.md#one-visitor-uses-up-the-site)) | Two instances allow twice as much, and a restart forgets | `security/RequestLimiter` | Count in a shared store | No |
| R-11 | A bank that answers only with errors holds up its own later statements ([why](../testing/known-gaps.md#a-bank-that-only-answers-with-errors)) | Its differences are found later | `reconciliation/Reconciliation` | Give up after a while and tell an operator | No |
| R-12 | Eight or more customers locked at once can turn others away for a moment ([why](../testing/known-gaps.md#many-locked-customers-at-once)) | `503`, and repeating is safe | `payments/InTransitGate` | A place for each bank | No |
| R-13 | The page of a bank looks for its messages among the latest 5,000 | A bank that has been quiet for long shows none | `console/OverviewConsole` | An index by bank, in a migration | No |
| R-14 | The ping that keeps the bank awake is not watched ([why](../testing/known-gaps.md#keep-awake-ping)) | The bank falls asleep, and the first payment waits | `paymentswitch/` | Make it a job like the others | No |
| R-15 | The pages were not tried in Safari and Firefox, nor by somebody with a screen reader | Unknown | `static/` | Try them | Yes, or anyone with the devices |
| R-16 | Merged branches are still on GitHub | The list of branches is long | GitHub | Delete them, and turn on **Automatically delete head branches** | Yes |

Conversion between currencies is not on this list. It is [outside the scope](../project/overview.md), not unfinished.
