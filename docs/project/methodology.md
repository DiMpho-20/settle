# Project methodology

## How the work is organised

Settle is built in phases, and the phases are grouped into two-week sprints of about 30 hours. The [roadmap](../design/roadmap.md) lists both. A sprint starts only after the previous one is reviewed and merged.

| Sprint | Delivered | Pull request | Merged |
|---|---|---|---|
| Foundation | Scope, domain model, invariants, first decisions | [1](https://github.com/DiMpho-20/settle/pull/1) | 19 December 2026 |
| 1 | Ledger core | [36](https://github.com/DiMpho-20/settle/pull/36) | 19 December 2026 |
| 2 | Concurrency control and the idempotent payments API | [37](https://github.com/DiMpho-20/settle/pull/37) | 19 December 2026 |
| 3 | Payments to other banks | [48](https://github.com/DiMpho-20/settle/pull/48) | 19 December 2026 |
| 4 | Failure simulation | [50](https://github.com/DiMpho-20/settle/pull/50) | 22 December 2026 |
| 5 | Outbox and reliable messaging | [51](https://github.com/DiMpho-20/settle/pull/51) | 22 December 2026 |
| Operator console | Operator desk and failure lab | [52](https://github.com/DiMpho-20/settle/pull/52) | 22 December 2026 |
| Deployment setup | Operator login, participant token and Render Blueprint | [53](https://github.com/DiMpho-20/settle/pull/53) | 22 December 2026 |
| 6 | Invariant checks and chaos testing | [54](https://github.com/DiMpho-20/settle/pull/54) | 23 December 2026 |
| 7 | Settlement and reconciliation | [55](https://github.com/DiMpho-20/settle/pull/55) | 23 December 2026 |
| 8 | Observability and load tests | [59](https://github.com/DiMpho-20/settle/pull/59) | 26 December 2026 |
| 9 | Findings of the audit, then hardening | [60](https://github.com/DiMpho-20/settle/pull/60), [61](https://github.com/DiMpho-20/settle/pull/61), [64](https://github.com/DiMpho-20/settle/pull/64), [65](https://github.com/DiMpho-20/settle/pull/65) | 27 to 29 December 2026 |
| 10 | Settlement in the console, documentation, licence and demo | [66](https://github.com/DiMpho-20/settle/pull/66) | 31 December 2026 |
| 11 | Findings of the audit, backup and restore, browser tests | [67](https://github.com/DiMpho-20/settle/pull/67) | 31 December 2026 |
| 12 | Several instances and guest access | [68](https://github.com/DiMpho-20/settle/pull/68) | 1 January 2027 |
| 13 | Several banks and incoming payments | [69](https://github.com/DiMpho-20/settle/pull/69) | 1 January 2027 |
| Homepage | Public homepage | [73](https://github.com/DiMpho-20/settle/pull/73) | 1 January 2027 |
| Accounts | Login page, sign-up and customer accounts | [74](https://github.com/DiMpho-20/settle/pull/74) | 1 January 2027 |
| 14 | Remediation of the second audit, payments and accounts in the console | [75](https://github.com/DiMpho-20/settle/pull/75) | 1 January 2027 |
| 15 | Accounts in full, overview and banks, monitoring with the login on, final audit | [77](https://github.com/DiMpho-20/settle/pull/77), [78](https://github.com/DiMpho-20/settle/pull/78), [79](https://github.com/DiMpho-20/settle/pull/79), [80](https://github.com/DiMpho-20/settle/pull/80), [81](https://github.com/DiMpho-20/settle/pull/81) | 2 January 2027 |

The backlog is in GitHub Issues: one epic per phase, and tasks with acceptance criteria for the sprints broken down so far.

## Working practices

- **One branch and one pull request per sprint** (`sprint-1`, `sprint-2`, …). It merges into `main` when CI is green and the work is reviewed. Large sprints can merge halfway and continue on the same branch.
- **Design first.** Each phase starts with a short design note or a [decision record](../adr/README.md).
- **Evidence last.** Each phase ends with the [invariant-to-test mapping](../testing/strategy.md#invariant-to-test-mapping) updated.
- **After each feature:** run the relevant tests and quality checks, update the docs, commit and push.
- **Commits** follow Conventional Commits: `feat:`, `fix:`, `docs:`, `test:`, `refactor:`, `chore:`.

## Where things are recorded

| Question | Where |
|---|---|
| What must always be true? | [Invariants](../architecture/invariants.md) |
| Why was it done this way? | [Decision records](../adr/README.md) |
| How does this part work, and what are its limits? | The design notes, such as [Outbox](../design/outbox.md) |
| How do we know it works? | [Testing strategy](../testing/strategy.md) |
| What is next? | [Roadmap](../design/roadmap.md) |
