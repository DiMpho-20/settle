# Settle

**A payment ledger and bank-switch simulator that books every payment once, even when networks, banks and its own processes fail.**

Messages between banks are delivered *at least* once. Each side recognises a repeated one, so its effect on the books happens once.

> Settle is a simulator. It does not connect to real banks or handle real money. All banks, customers and payments are synthetic. Its messages are simplified versions of ISO 20022 messages and claim no compliance.

![The failure lab: the bank pays, stops halfway through its answer, and Settle finds out without paying twice](docs/design/images/console-lab.png)

## The problem

A bank sends R250 to another bank and gets no answer. Did the money arrive? If it refunds the customer and the other bank did pay, the money is paid twice. If it does nothing and the message was lost, the money is gone. The network cannot tell the two apart.

Settle is one bank and its payment switch, built around that question. It never guesses: a payment without an answer is *unknown* until there is evidence, and every cent can be traced through an accounting history that nobody can edit.

## What it guarantees

| Guarantee | How | Test |
|---|---|---|
| Every ledger entry balances, and history is never edited | Double-entry postings, checked by PostgreSQL itself | [`AppendOnlyLedgerTest`](settle-core/src/test/java/dev/settle/core/ledger/AppendOnlyLedgerTest.java) |
| Repeating a request never pays twice | Idempotency keys with a fingerprint of the request | [`ConcurrentDuplicateRequestTest`](settle-core/src/test/java/dev/settle/core/api/ConcurrentDuplicateRequestTest.java) |
| Simultaneous payments never corrupt a balance | Row locks in a fixed order. A naive version fails the same test | [`HotAccountConcurrencyTest`](settle-core/src/test/java/dev/settle/core/concurrency/HotAccountConcurrencyTest.java) |
| A crash loses no committed payment | Transactional outbox: the intent to send commits with the payment | [`CrashBetweenStepsTest`](settle-core/src/test/java/dev/settle/core/payments/CrashBetweenStepsTest.java) |
| Silence from a bank never causes a refund | `UNKNOWN` state, status enquiries, and expiry of instructions | [`FailureScenariosTest`](settle-core/src/test/java/dev/settle/core/FailureScenariosTest.java) |
| Two Settles on one database behave like one | Nothing that matters is kept in memory | [`TwoInstancesTest`](settle-core/src/test/java/dev/settle/core/instances/TwoInstancesTest.java) |
| Settling twice pays once, and every difference with a bank is found | One entry per cycle; statements matched line by line | [`SettlementTest`](settle-core/src/test/java/dev/settle/core/settlement/SettlementTest.java), [`StatementMatcherTest`](settle-core/src/test/java/dev/settle/core/reconciliation/StatementMatcherTest.java) |

All 19 rules are in the [invariants specification](docs/architecture/invariants.md), each with what enforces it.

## Architecture

```mermaid
flowchart LR
    Client[API client] -->|payment + idempotency key| Settle
    Operator[Operator console] --> Settle
    subgraph Settle["Settle: one application, separate modules"]
        Payments --> Ledger
        Payments --> Outbox --> Switch
        Settlement --> Ledger
        Reconciliation --> Switch
    end
    Settle --> DB[(PostgreSQL)]
    Switch -->|instructions, enquiries, statement requests| Bank[Simulated bank]
    Bank -->|status reports| Payments
```

The simulated bank is a separate application, because failure between processes is the subject. Everything inside Settle shares one database and its transactions, so no message broker and no distributed transaction is needed. The [technical tour](docs/tour.md) explains the design on one page, and the [decision records](docs/adr/README.md) give the alternatives.

Java 25, Spring Boot 4, PostgreSQL 18 with explicit SQL, Flyway, Testcontainers, Docker Compose, GitHub Actions. The console is plain HTML, CSS and JavaScript.

## Try it

You need Docker.

```bash
git clone https://github.com/DiMpho-20/settle.git && cd settle
docker compose up --build
```

The first build takes several minutes. Once the log shows `Started SettleApplication`:

1. Open the [failure lab](http://localhost:8080/console/lab.html) and choose **Stop halfway**. The bank pays, then stops in the middle of its answer. After about three seconds both banks' books are compared.
2. Open the [operator desk](http://localhost:8080) and choose that payment, to see each message and each debit and credit.
3. Run `./scripts/demo.sh` for the API: a payment, a repeated request, a reused key and an overdraft.

The [demo](docs/demo.md) continues with settlement and reconciliation. The [setup guide](docs/setup.md) covers ports, configuration and problems. Interactive API documentation is at <http://localhost:8080/swagger-ui.html>.

### Several instances

```bash
docker compose -f compose.yaml -f compose.instances.yaml up --build
./scripts/demo-instances.sh    # in a second terminal
```

Two Settles share one database behind a gateway. The script sends one request ten times at once, then kills an instance while payments are being made, and checks that every payment was taken once ([how it works](docs/operations/several-instances.md)).

## Evidence

- **530 automated tests** run against a real PostgreSQL. After every integration test, a checker compares the whole database with the invariants.
- **Failure scenarios:** fourteen tests run Settle against a bank that loses, delays, repeats, contradicts, stalls or crashes, and compare both banks' books afterwards.
- **[Chaos runs](docs/design/chaos-testing.md#results):** in eight minutes of random faults, Settle was killed 50 times and the bank 55 times while clients made 8,646 payments. Every payment ended once, and the bank had credited exactly what Settle cleared. The seeds are published.
- **Every safeguard is needed:** a nightly job takes 16 protections of the money out of a copy of the code, one at a time, and a test has to fail each time.
- **[Concurrency experiment](docs/design/concurrency-experiments.md):** with 32 writers on one account, ordered row locks completed all 800 transfers. Three alternatives stayed correct but gave up on more than 80% of them.
- **[Load tests](docs/design/load-testing.md):** on a shared 4-core machine, 1,000 payments a second between Settle's own accounts, and 156 a second to the other bank and back. Every invariant held afterwards.

## What it does not do

- It receives no payments from other banks, so settlement goes in one direction.
- It is not ready for production. There is one operator login, besides guests who may only look, and [Known gaps](docs/testing/known-gaps.md) lists open weaknesses.
- It does not convert currencies.

## Repository layout

```
settle-core/             Settle itself: ledger, payments, switch, outbox, API and operator console
participant-simulator/   a simulated bank, run as a separate application
settle-messages/         the messages the two exchange
gateway/                 the gateway in front of two instances
scripts/                 demos, load tests, backup and restore, and the check of the safeguards
load/                    the k6 load scenarios
monitoring/              Prometheus and Grafana configuration, with the dashboard
docs/                    documentation, one folder per subject (see below)
```

## Testing

```bash
./mvnw verify    # needs Docker and JDK 25
```

The [testing quickstart](docs/testing/quickstart.md) shows how to run one test, and the [strategy](docs/testing/strategy.md) which test covers which rule. Browser tests run with `-Pbrowser` ([how](docs/testing/quickstart.md#browser-tests)). Chaos runs start with `./mvnw -pl settle-core -am test -Pchaos` ([options](docs/design/chaos-testing.md#a-chaos-run)).

## Deployment

Settle is not deployed. It can run online on Render's free tier, with an operator login in front of it: `render.yaml` describes the app, the token-protected simulated bank and PostgreSQL 18. See [docs/deployment.md](docs/deployment.md) for what the free tier means, what protects the public deployment, and the first-deployment steps.

## Documentation

Grouped by subject in `docs/`. [docs/index.md](docs/index.md) is the map of the whole set.

| Group | Contents |
|---|---|
| [docs/tour.md](docs/tour.md), [docs/demo.md](docs/demo.md) | The system on one page, and what to show |
| [docs/setup.md](docs/setup.md) | Running Settle locally, configuration and troubleshooting |
| [docs/deployment.md](docs/deployment.md) | Running Settle online on Render |
| [docs/operations/](docs/operations/) | [Backup and restore](docs/operations/backup-and-restore.md), [several instances](docs/operations/several-instances.md) |
| [docs/implementation/](docs/implementation/) | Audit, milestones and what has been finished |
| [docs/architecture/](docs/architecture/) | Components and payment flow, domain model, invariants, technology stack |
| [docs/api/reference.md](docs/api/reference.md) | Every endpoint with its request, response and errors |
| [docs/testing/](docs/testing/) | Test strategy, invariant-to-test mapping and the quickstart |
| [docs/project/](docs/project/) | Problem and scope, and how the work is planned |
| [docs/design/](docs/design/) | Roadmap and the design note behind each phase |
| [docs/adr/](docs/adr/) | Architecture decision records |

To read it as a website: `pip install -r requirements.txt && mkdocs serve`, then open http://127.0.0.1:8000.

## Contributing

Run `./mvnw verify` before pushing. Commits follow Conventional Commits (`feat:`, `fix:`, `docs:`, `test:`, `refactor:`, `chore:`), one logical change each. Weaknesses are reported as described in the [security policy](SECURITY.md).

## Licence

[MIT](LICENSE). The bundled font, Schibsted Grotesk, has [its own licence](settle-core/src/main/resources/static/console/schibsted-grotesk-OFL.txt).
