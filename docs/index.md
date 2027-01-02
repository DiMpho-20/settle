# Settle — Project Documentation

Welcome to the technical documentation for **Settle**, a payment ledger and switch simulator that books every payment once, even when networks, other banks and its own processes fail.

Everything is simulated. There are no real banks and no real money.

## Live

- **[Settle](https://dm20-settle.onrender.com):** the running app. Choose **Log in**, then **Look around as a guest**. The free server sleeps when nobody uses it, so the first page can take two to three minutes.
- **API base URL:** `https://dm20-settle.onrender.com`, with every endpoint in the [API reference](api/reference.md).
- **[Source code](https://github.com/DiMpho-20/settle)** on GitHub.

## Quick Links

- **[Technical Tour](tour.md):** the whole system on one page.
- **[Demo](demo.md):** what to show, in which order, and what it proves.
- **[Setup Guide](setup.md):** run Settle locally, try the demos, change ports and settings, and fix common problems.
- **[System Architecture](architecture/overview.md):** the components, what each is responsible for, and how a payment flows through them.
- **[Methodology](project/methodology.md):** how the work is planned, reviewed and recorded.
- **[API Reference](api/reference.md):** every endpoint with its request, response and errors.
- **[Testing](testing/strategy.md):** how each rule is tested, including under failure.
- **[User Stories](project/user-stories.md):** what Settle does for the people who use it, with acceptance tests.
- **[Third-Party Code](project/third-party.md):** every library and service, and why it was chosen.
- **[Invariants](architecture/invariants.md):** the rules that must always hold, and what enforces each one.
- **[Deployment](deployment.md):** run Settle online on Render, and what protects it there.

## Documentation Map

The pages are grouped by subject, one folder per group.

| Group | Pages |
|---|---|
| **Root** | This page, the [Technical tour](tour.md), the [Demo](demo.md), the [Setup guide](setup.md) and [Deployment](deployment.md) |
| **[Architecture](architecture/overview.md)** | [Overview](architecture/overview.md): components and payment flow; [Domain model](architecture/domain-model.md): accounts, entries, payments and their states; [Invariants](architecture/invariants.md): the correctness specification; [Technology stack](architecture/tech-stack.md): what was chosen and why |
| **[API](api/reference.md)** | [API reference](api/reference.md): every endpoint of Settle and of the simulated bank |
| **[Testing](testing/strategy.md)** | [Strategy](testing/strategy.md): test layers, failure scenarios and the invariant-to-test mapping; [Quickstart](testing/quickstart.md): what to do when adding a feature; [Known gaps](testing/known-gaps.md); [Dependency security](testing/dependency-security.md) |
| **[Project](project/overview.md)** | [Overview](project/overview.md): problem, objectives and scope; [Methodology](project/methodology.md): how the work is planned, reviewed and recorded; [User stories](project/user-stories.md): with acceptance tests; [Third-party code](project/third-party.md): what is used and why |
| **[Design](design/roadmap.md)** | [Roadmap](design/roadmap.md); [Ledger schema](design/ledger-schema.md); [Payments API contract](design/payments-api.md); [Concurrency experiment](design/concurrency-experiments.md); [Off-us payments](design/off-us-payments.md); [Failure handling](design/failure-handling.md); [Incoming payments](design/incoming-payments.md); [Outbox](design/outbox.md); [Operator console](design/operator-console.md); [Customer accounts](design/customer-accounts.md); [Chaos testing](design/chaos-testing.md); [Settlement and reconciliation](design/settlement.md); [Observability](design/observability.md); [Load testing](design/load-testing.md); [Limits explained](design/limits-explained.md) |
| **[Operations](operations/backup-and-restore.md)** | [Backup and restore](operations/backup-and-restore.md), [several instances](operations/several-instances.md), [access and limits](operations/access.md), [repository settings](operations/repository-settings.md) |
| **[Implementation](implementation/IMPLEMENTATION_STATUS.md)** | [Status](implementation/IMPLEMENTATION_STATUS.md), [Milestones](implementation/MILESTONES.md), [Audit](implementation/AUDIT.md), [Remediation](implementation/AUDIT_REMEDIATION.md), [Final audit](implementation/FINAL_AUDIT.md), [Remaining work](implementation/REMAINING_WORK.md), [Handover](implementation/HANDOVER.md) |
| **[Decisions](adr/README.md)** | [Architecture decision records](adr/README.md): each decision, its alternatives and its cost |

## Technical Stack Overview

| Layer | Technology |
|---|---|
| **Language** | Java 25 |
| **Framework** | Spring Boot 4 on virtual threads |
| **Database** | PostgreSQL 18, with explicit SQL through `JdbcClient` and Flyway migrations |
| **Messaging** | Transactional outbox in PostgreSQL; HTTP and JSON between banks |
| **Operator console** | Plain HTML, CSS and JavaScript, served by Settle |
| **Testing** | JUnit 6, AssertJ, Testcontainers, ArchUnit |
| **Observability** | Micrometer, Prometheus and Grafana; OpenTelemetry and Jaeger; k6 for load |
| **Build and CI** | Maven with three modules, Docker Compose, GitHub Actions |
| **Hosting** | Render, described in `render.yaml`; this site on Netlify |

The reasons are in [Technology stack](architecture/tech-stack.md).

## Sprint 1 Summary

Sprint 1 delivers a ledger that cannot be corrupted ([PR 36](https://github.com/DiMpho-20/settle/pull/36)).

- **Double-entry ledger:** every movement of money is a journal entry whose postings sum to zero.
- **Rules in the database:** triggers and permissions refuse unbalanced entries, mixed currencies and edits to history.
- **Derived balances:** a cached balance can always be recomputed from the postings.
- **Invariant checker:** read-only queries that run after every integration test.
- **Scaffolding:** Maven modules, Docker Compose and CI.

## Sprint 2 Summary

Sprint 2 makes transfers safe under concurrency and requests safe to retry ([PR 37](https://github.com/DiMpho-20/settle/pull/37)).

- **Row locks in a fixed order:** chosen after [measuring five strategies](design/concurrency-experiments.md) on one busy account.
- **Overdraft floors:** checked under the same locks, with a database constraint behind them.
- **Payments API:** on-us payments through `POST /payments`.
- **Idempotency keys:** twenty simultaneous requests with one key make one payment.

## Sprint 3 Summary

Sprint 3 sends payments to other banks ([PR 48](https://github.com/DiMpho-20/settle/pull/48)).

- **Payment state machine:** every transition is checked and logged.
- **The switch:** sends each instruction with a stable message id and records every attempt.
- **Simulated bank:** a separate application with its own books.
- **Status reports:** applied exactly once, however often they arrive.

## Sprint 4 Summary

Sprint 4 makes the other bank fail, and keeps the money right ([PR 50](https://github.com/DiMpho-20/settle/pull/50)).

- **Unknown outcomes:** a timeout moves a payment to `UNKNOWN` and never refunds anyone.
- **Status enquiries:** Settle asks the bank what happened and acts only on evidence.
- **Safe refunds:** an instruction expires, so "never received" can be trusted once it can no longer arrive.
- **Faults on request:** the simulated bank loses, delays, repeats, reorders, rejects, contradicts or crashes.

## Sprint 5 Summary

Sprint 5 makes sure nothing Settle accepts is lost, even if Settle crashes ([PR 51](https://github.com/DiMpho-20/settle/pull/51)).

- **Transactional outbox:** the intent to send commits together with the payment.
- **Relay:** delivers at least once and retries under the same message id.
- **Dead letters:** what Settle stops retrying is listed for a person.
- **Audited repairs:** every action by an operator needs a name and a reason, and unsafe ones are refused.

The [operator console](design/operator-console.md) followed ([PR 52](https://github.com/DiMpho-20/settle/pull/52)): a desk for payments that need a person, and a failure lab that breaks the simulated bank.

## Sprint 6 Summary

Sprint 6 breaks everything at random and compares the books afterwards ([PR 54](https://github.com/DiMpho-20/settle/pull/54)).

- **Chaos runs:** both processes are killed and the network is cut while eight clients keep paying. All [eight published runs](design/chaos-testing.md#results) ended with both sides' books in agreement.
- **Random step-by-step tests:** a failing sequence can be replayed exactly from its seed.
- **Invariant checks from the command line:** against any Settle database, including a running one.

The [deployment setup](deployment.md) was added alongside it ([PR 53](https://github.com/DiMpho-20/settle/pull/53)): an operator login, a token shared with the simulated bank, and a Render Blueprint.

## Sprint 7 Summary

Sprint 7 pays the other banks once a day and checks their statements against Settle's records ([PR 55](https://github.com/DiMpho-20/settle/pull/55)).

- **Settlement cycles:** every cleared payment belongs to exactly one cycle, decided by the daily cut-off.
- **One entry per cycle:** it pays every bank its total, and settling again posts nothing.
- **Reconciliation:** each line of a bank's statement is matched with a payment, or raised as an exception with a reason.
- **Exceptions for a person:** closing one records who and why, and never changes the ledger.

## Sprint 8 Summary

Sprint 8 makes Settle's behaviour visible and measures it ([PR 59](https://github.com/DiMpho-20/settle/pull/59)).

- **Correlation ids:** one id finds every log line about a payment, in Settle and at the bank.
- **Traces that survive a crash:** a payment is one trace, even when a restarted Settle finishes it.
- **Metrics and a dashboard:** what is in flight, what is stuck and what needs a person.
- **Load tests:** [throughput and latency](design/load-testing.md) of three workloads, with the books checked afterwards.

## Sprint 9 Summary

Sprint 9 fixes what an audit of the finished system found ([PR 60](https://github.com/DiMpho-20/settle/pull/60), [61](https://github.com/DiMpho-20/settle/pull/61), [64](https://github.com/DiMpho-20/settle/pull/64), [65](https://github.com/DiMpho-20/settle/pull/65)).

- **One deadline per call:** a bank that stops in the middle of an answer can no longer hold up other work.
- **Bounded waits:** a locked account or a frozen database leads to an error within seconds, not to a queue without end.
- **Stricter rules in the database:** a committed entry never gains a posting, and a payment is cleared or reversed, never both.
- **Stricter input:** sizes are limited, unknown fields are refused, and a bank's text is checked before it is stored.

## Sprint 10 Summary

Sprint 10 makes the result easier to see and to check ([PR 66](https://github.com/DiMpho-20/settle/pull/66)).

- **Settlement in the console:** each cycle with what the banks say, and both records of every difference side by side.
- **Ledger entries of a payment:** its debits and credits, next to its messages and states.
- **A seventh failure in the lab:** the bank stops halfway through its answer.
- **Documentation:** a [technical tour](tour.md), a [demo](demo.md), a licence and a security policy.

## Sprint 11 Summary

Sprint 11 closes the remaining findings of the audit ([PR 67](https://github.com/DiMpho-20/settle/pull/67)).

- **Protected payments:** the database refuses to change what a payment is for, or to move it in a way that is not allowed.
- **Safer messages:** a bank that uses a message id twice for different things is noticed, and one bad statement no longer holds up the next.
- **Safer login:** an action carries the name that signed in, and guessing passwords is slowed down.
- **Backup and restore:** [scripts](operations/backup-and-restore.md) that are tested, up to running on the restored database.
- **More evidence:** browser tests of the console, and a nightly check that a test notices each missing safeguard.

## Sprint 12 Summary

Sprint 12 lets several Settles work together, and lets visitors look at one ([PR 68](https://github.com/DiMpho-20/settle/pull/68)).

- **Several instances:** [two or more processes](operations/several-instances.md) on one database behave like one, also when one of them is killed.
- **Guests:** a visitor can look at the console without an account. Names are left out, and nothing can be changed.
- **Refund of a payment that was never sent:** an operator can give the money back at once, since no bank has heard of it.

## Sprint 13 Summary

Sprint 13 turns one bank into several, and lets them pay Settle's customers ([PR 69](https://github.com/DiMpho-20/settle/pull/69)).

- **Several banks:** each has its own [secret, books and behaviour](adr/0017-several-banks-by-configuration.md), and one that is down does not delay the others.
- **Incoming payments:** [credited once](design/incoming-payments.md), however often the message arrives, with the same answer every time.
- **Netting:** settlement moves only the difference, and statements are compared in both directions.
- **A flood of requests** no longer ends the process, a weakness that the new chaos runs found.

## Sprint 14 Summary

Sprint 14 closes the findings of the [second audit](implementation/AUDIT_REMEDIATION.md) and adds what was still missing ([PR 75](https://github.com/DiMpho-20/settle/pull/75)).

- **Payments and accounts in the console:** every payment can be found and made there, and each account has a statement.
- **Returns:** an operator can [send an incoming payment back](design/incoming-payments.md#sending-one-back), once.
- **A central bank that can say no:** a cycle is [settled only when it confirms](design/settlement.md#when-the-central-bank-does-not-confirm).
- **Guests can try it:** with [demo accounts of their own](operations/access.md), and limits that keep one visitor from using up the site.
- **Balances kept by the database,** and a clock that all instances share.

## Homepage and Customer Accounts

A public [homepage](design/operator-console.md#homepage) ([PR 73](https://github.com/DiMpho-20/settle/pull/73)) says what Settle is, and [anyone can sign up](design/customer-accounts.md) for an account with pretend money ([PR 74](https://github.com/DiMpho-20/settle/pull/74)).

## Sprint 15 Summary

Sprint 15 finishes what a stranger would still have missed ([PR 78](https://github.com/DiMpho-20/settle/pull/78), [79](https://github.com/DiMpho-20/settle/pull/79), [80](https://github.com/DiMpho-20/settle/pull/80), [81](https://github.com/DiMpho-20/settle/pull/81)).

- **A customer's own account, in full:** every payment with what happened to it, a statement, notes and a new password.
- **[Overview](design/operator-console.md#overview) and [banks](design/operator-console.md#banks):** one page says whether all is well, and another shows each bank and breaks it.
- **Monitoring and demos with the login on,** and a warning when a background job keeps failing.
- **One test for the whole journey,** and one that checks every page for accessibility.
- **A [final audit](implementation/FINAL_AUDIT.md)** and an honest list of [what remains](implementation/REMAINING_WORK.md).

## Where to Read On

[Implementation status](implementation/IMPLEMENTATION_STATUS.md) says what is finished. [Limits explained](design/limits-explained.md) says why the limits are as they are, and [Known gaps](testing/known-gaps.md) lists what is still open.
