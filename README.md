# Settle

**A payment ledger and bank-switch simulator that books every payment once, even when networks, banks and its own processes fail.**

Messages between banks are delivered *at least* once. Each side recognises a repeated one, so its effect on the books happens once.

## Links

| | |
|---|---|
| **Live app** | **[dm20-settle.onrender.com](https://dm20-settle.onrender.com)** |
| **Try it** | [Sign up](https://dm20-settle.onrender.com/home/sign-up.html) with an invented address and get R1,000 of pretend money, or [look around as a guest](https://dm20-settle.onrender.com/console/login.html) |
| **Documentation** | **[settle-docs.netlify.app](https://settle-docs.netlify.app/)** |
| **API** | Base URL `https://dm20-settle.onrender.com`, [every endpoint with examples](https://settle-docs.netlify.app/api/reference/) |
| **API in the browser** | [Swagger UI](https://dm20-settle.onrender.com/swagger-ui.html), open to everyone to read. Sending a request needs a login, except [locally](#run-it-on-your-own-computer) |
| **What is left** | [Final audit](docs/implementation/FINAL_AUDIT.md) and [remaining work](docs/implementation/REMAINING_WORK.md), 2 January 2027 |
| **Is it up?** | [Health check](https://dm20-settle.onrender.com/actuator/health) |

The app runs on a free server that sleeps when nobody uses it, so the first page can take two to three minutes.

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
| Another bank can repeat a payment, and the customer is credited once | One decision for each message and reference, committed together with the answer | [`ReceiveInstructionTest`](settle-core/src/test/java/dev/settle/core/incoming/ReceiveInstructionTest.java) |
| Two Settles on one database behave like one | Nothing that matters is kept in memory | [`TwoInstancesTest`](settle-core/src/test/java/dev/settle/core/instances/TwoInstancesTest.java) |
| Settling pays once and only when the central bank confirms it, and every difference with a bank is found | One reference and one entry for each cycle; statements matched line by line | [`CentralBankTest`](settle-core/src/test/java/dev/settle/core/settlement/CentralBankTest.java), [`StatementMatcherTest`](settle-core/src/test/java/dev/settle/core/reconciliation/StatementMatcherTest.java) |

All 24 rules are in the [invariants specification](docs/architecture/invariants.md), each with what enforces it.

## What it does

- **Payments** between customers and to other banks, each with its states, messages and ledger entries.
- **Incoming payments** from other banks, credited once, and returned if they were sent by mistake.
- **Accounts** with a balance and a statement.
- **Settlement** of the difference with each bank after a daily cut-off, and comparison with the banks' statements.
- **Repairs by a person** where a machine must not decide, each with a name and a reason.
- **A failure lab** that breaks a bank in eight ways while you watch.
- **An overview** of the day, and a page for each bank with its health, its messages and its faults.
- **Customers** who sign up and use their own account, and guests who try the console with demo accounts.

![The overview: what happened in the last day, what waits for a person, and whether the banks answer](docs/design/images/console-overview.png)

![The list of payments, and one payment with everything that happened to it](docs/design/images/console-payments.png)

## The life of a payment

```mermaid
stateDiagram-v2
    [*] --> ACCEPTED: the customer's money is set aside
    [*] --> REJECTED: not enough money
    [*] --> COMPLETED: both customers are at Settle
    ACCEPTED --> ROUTED: the other bank has the instruction
    ACCEPTED --> UNKNOWN: no answer
    ROUTED --> UNKNOWN: no report in time
    UNKNOWN --> ROUTED: the bank is still working on it
    ROUTED --> CLEARED: the bank paid
    UNKNOWN --> CLEARED: an enquiry shows that it paid
    ROUTED --> REVERSED: the bank refused
    UNKNOWN --> REVERSED: it can no longer arrive, or a refusal turned up
    CLEARED --> SETTLED: the central bank confirmed the day
```

The customer's money is set aside before the other bank hears anything. It is paid out only when that bank says so, and given back only when the payment can no longer happen. `UNKNOWN` is the state this project is about: Settle asks until it knows. The [domain model](docs/architecture/domain-model.md) has the ledger entry of each step.

## Architecture

```mermaid
flowchart LR
    Client[API client] -->|payment + idempotency key| Settle
    Operator[Operator console] --> Settle
    subgraph Settle["Settle: one application, separate modules"]
        Payments --> Ledger
        Payments --> Outbox --> Switch
        Incoming[Incoming payments] --> Ledger
        Settlement --> Ledger
        Settlement --> CB[Simulated central bank]
        Reconciliation --> Switch
    end
    Settle --> DB[(PostgreSQL)]
    Switch -->|instructions, enquiries, statement requests| Bank[Simulated banks, one process each]
    Bank -->|status reports| Payments
    Bank -->|payments to Settle's customers| Incoming
```

Each simulated bank is a process of its own, because failure between processes is the subject. Everything inside Settle shares one database and its transactions, so no message broker and no distributed transaction is needed. The [technical tour](docs/tour.md) explains the design on one page, and the [decision records](docs/adr/README.md) give the alternatives.

## Technology

| | |
|---|---|
| Application | Java 25, Spring Boot 4, Spring Security |
| Data | PostgreSQL 18 with explicit SQL, Flyway |
| Pages | HTML, CSS and JavaScript without a framework |
| Tests | JUnit, Testcontainers, Playwright, axe-core, ArchUnit, k6 |
| Operation | Docker Compose, GitHub Actions, Prometheus, Grafana, Jaeger, Render, Neon |

The [reasons](docs/architecture/tech-stack.md) are in the documentation.

## Run it on your own computer

The [live app](https://dm20-settle.onrender.com) needs no installation. To run everything yourself, including the simulated banks, you need Docker. The `localhost` addresses below are those of your own copy.

```bash
git clone https://github.com/DiMpho-20/settle.git && cd settle
docker compose up --build
```

The first build takes several minutes. Once the log shows `Started SettleApplication`:

1. Open the [overview](http://localhost:8080/console/overview.html), which leads to everything else. In the [failure lab](http://localhost:8080/console/lab.html) choose **Stop halfway**. The bank pays, then stops in the middle of its answer. After about three seconds both banks' books are compared.
2. Open the [operator desk](http://localhost:8080/console/desk.html) and choose that payment, to see each message and each debit and credit.
3. Open [Incoming](http://localhost:8080/console/incoming.html) and choose **Send five copies**. A bank sends one payment five times at once, and the customer is credited once.
4. Run `./scripts/demo.sh` for the API: a payment, a repeated request, a reused key and an overdraft.

The [demo](docs/demo.md) continues with settlement and reconciliation. The [setup guide](docs/setup.md) covers ports, configuration and problems. Your copy's interactive API documentation is at <http://localhost:8080/swagger-ui.html>.

### Who can use what

| | Locally | On the live demo |
|---|---|---|
| Console | No login | **Look around as a guest**: names are hidden, and you can open demo accounts, pay and run the failure lab |
| Own account | [With the login on](docs/setup.md) | **Sign up**. No email is sent, and an invented address is fine |
| Operator | No login | For the owner only |

The exact list is in [Access, guests and limits](docs/operations/access.md).

### Make a bank fail

The [failure lab](http://localhost:8080/console/lab.html) breaks a bank in eight ways and compares both sides' books. From the command line, `./scripts/demo-failures.sh` loses an answer, loses an instruction and crashes the bank. Any fault can also be set directly ([all of them](docs/design/failure-handling.md#making-the-bank-misbehave)):

```bash
curl -X PUT http://localhost:8090/admin/behaviour -H 'Content-Type: application/json' -d '{"instructionFault": "LOSE"}'
curl -X PUT http://localhost:8090/admin/behaviour -H 'Content-Type: application/json' -d '{}'    # back to normal
```

Two banks run side by side: `SIMA` answers quickly, and `SIMB` takes five seconds. `SIM_BANK_B_PROFILE=unavailable docker compose up` keeps the second one down, and payments to the first go on.

### Let a bank pay a customer

![Incoming payments: a bank sends one payment five times at once, and the customer is credited once](docs/design/images/console-incoming.png)

```bash
./scripts/demo-incoming.sh
```

The bank sends five copies at once, loses answers, uses a reference twice, sends too late, and sends while Settle is stopped. The customer is credited once each time, or not at all ([how it works](docs/design/incoming-payments.md)).

### Several instances

```bash
docker compose -f compose.yaml -f compose.instances.yaml up --build
./scripts/demo-instances.sh    # in a second terminal
```

Two Settles share one database behind a gateway. The script sends one request ten times at once, then kills an instance while payments are being made, and checks that every payment was taken once ([how it works](docs/operations/several-instances.md)).

## Evidence

- **790 automated tests**, most of them against a real PostgreSQL. After every integration test, a checker compares the whole database with the invariants.
- **56 browser tests** use the pages as a person does, also at the width of a phone. One of them follows somebody through everything, and one checks every page for accessibility.
- **Failure scenarios:** fourteen tests run Settle against a bank that loses, delays, repeats, contradicts, stalls or crashes, and compare both banks' books afterwards.
- **[Chaos runs](docs/design/chaos-testing.md#results):** in eight minutes of random faults, Settle was killed 50 times and the bank 55 times while clients made 8,646 payments. Later runs with two instances and payments in both directions ended the same way. Every payment ended once, and the bank had credited exactly what Settle cleared. The seeds are published.
- **Every safeguard is needed:** a nightly job takes 48 protections of the money out of a copy of the code, one at a time, and a test has to fail each time.
- **[Concurrency experiment](docs/design/concurrency-experiments.md):** with 32 writers on one account, ordered row locks completed all 800 transfers. Three alternatives stayed correct but gave up on more than 80% of them.
- **[Load tests](docs/design/load-testing.md):** on a shared 4-core machine, 1,000 payments a second between Settle's own accounts, and 156 a second to the other bank and back. Every invariant held afterwards.

## Known limitations

- It has no limit on what another bank may owe until the cut-off, and a bank cannot ask for its money back. An operator can return it.
- It is not ready for production. There is one shared operator login, so nothing needs a second person's approval. Nobody checks names or looks for fraud, and [Remaining work](docs/implementation/REMAINING_WORK.md) lists what is open, with its priority.
- A customer who forgets their password cannot reset it, because Settle sends no email.
- The live app runs on free servers. It sleeps, and one visitor can wait for minutes.
- It does not convert currencies.

## Repository layout

```
settle-core/             Settle itself: ledger, payments, switch, outbox, API and operator console
participant-simulator/   a simulated bank; one process for each bank, with a profile
settle-messages/         the messages the two exchange
gateway/                 the gateway in front of two instances
scripts/                 demos, load tests, backup and restore, and the check of the safeguards
load/                    the k6 load scenarios
monitoring/              Prometheus and Grafana configuration, with the dashboard
docs/                    documentation, one folder per subject (see below)
```

## Configure the environment

- **Settings** are environment variables with defaults for local use. The [setup guide](docs/setup.md#configuration) lists them, and the [deployment page](docs/deployment.md#configuration-reference) those for running online. No secret is in the repository. The passwords in `compose.yaml` are for a stack that only your own computer can reach.
- **The database** needs no setup. Flyway runs the [migrations](settle-core/src/main/resources/db/migration) at every start, as the owner of the schema. The application itself connects as a role that cannot change history.
- **Backup and restore:** `scripts/backup.sh` writes a checksummed dump, and `scripts/restore.sh` restores it into a new database and checks every invariant there ([steps](docs/operations/backup-and-restore.md)).
- **From an IDE:** start `docker compose up postgres`, then `SettleApplication` ([details](docs/setup.md#running-settle-from-an-ide)).

## Run the tests

```bash
./mvnw verify    # needs Docker and JDK 25
```

The [testing quickstart](docs/testing/quickstart.md) shows how to run one test, and the [strategy](docs/testing/strategy.md) which test covers which rule. Browser tests run with `-Pbrowser` ([how](docs/testing/quickstart.md#browser-tests)). Chaos runs start with `./mvnw -pl settle-core -am test -Pchaos` ([options](docs/design/chaos-testing.md#a-chaos-run)).

## Deployment

Settle runs at [dm20-settle.onrender.com](https://dm20-settle.onrender.com), on Render's free tier with its database on Neon's free plan. `render.yaml` describes both applications, and asks Render to deploy a merge to `main` once its checks pass. [docs/deployment.md](docs/deployment.md) says what the free plans mean for Settle, what protects it in public, and how to set it up.

## Documentation

**Read it online at [settle-docs.netlify.app](https://settle-docs.netlify.app/).** The pages are Markdown files in `docs/`, grouped by subject, and [docs/index.md](docs/index.md) is the map of the whole set.

| Group | Contents |
|---|---|
| [docs/tour.md](docs/tour.md), [docs/demo.md](docs/demo.md) | The system on one page, and what to show |
| [docs/setup.md](docs/setup.md) | Running Settle locally, configuration and troubleshooting |
| [docs/deployment.md](docs/deployment.md) | Running Settle online on Render |
| [docs/operations/](docs/operations/) | [Backup and restore](docs/operations/backup-and-restore.md), [several instances](docs/operations/several-instances.md), [access and limits](docs/operations/access.md), [repository settings](docs/operations/repository-settings.md) |
| [docs/implementation/](docs/implementation/) | [Status](docs/implementation/IMPLEMENTATION_STATUS.md), [final audit](docs/implementation/FINAL_AUDIT.md), [remaining work](docs/implementation/REMAINING_WORK.md), [handover](docs/implementation/HANDOVER.md) |
| [docs/architecture/](docs/architecture/) | Components and payment flow, domain model, invariants, technology stack |
| [docs/api/reference.md](docs/api/reference.md) | Every endpoint with its request, response and errors |
| [docs/testing/](docs/testing/) | Test strategy, invariant-to-test mapping and the quickstart |
| [docs/project/](docs/project/) | Problem and scope, and how the work is planned |
| [docs/design/](docs/design/) | Roadmap and the design note behind each phase |
| [docs/adr/](docs/adr/) | Architecture decision records |

To preview a change: `pip install -r requirements.txt && mkdocs serve`, then open http://127.0.0.1:8000.

## Contributing

Run `./mvnw verify` before pushing. CI also runs [format and mistake checks](docs/testing/quickstart.md#2-run-it). Commits follow Conventional Commits (`feat:`, `fix:`, `docs:`, `test:`, `refactor:`, `chore:`), one logical change each. Weaknesses are reported as described in the [security policy](SECURITY.md).

## Licence

[MIT](LICENSE). The bundled font, Schibsted Grotesk, has [its own licence](settle-core/src/main/resources/static/console/schibsted-grotesk-OFL.txt).
