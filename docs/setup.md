# Setup guide

## Prerequisites

| Tool | Version | Notes |
|---|---|---|
| Docker | Any recent version with Compose | Runs the whole system, and PostgreSQL for the tests |
| JDK | 25 | Only needed to build or test outside Docker |
| Maven | None | The wrapper `./mvnw` downloads the right version |

## Quickstart

### 1. Clone the repository

```bash
git clone https://github.com/DiMpho-20/settle.git
cd settle
```

### 2. Start everything

```bash
docker compose up --build
```

The first build downloads the JDK image and the Maven dependencies, which can take several minutes. Settle is ready once the log shows `Started SettleApplication`.

| Service | Address |
|---|---|
| Operator console: desk, [settlement](design/operator-console.md#settlement), failure lab | <http://localhost:8080> |
| Interactive API docs | <http://localhost:8080/swagger-ui.html> |
| Health check | <http://localhost:8080/actuator/health> |
| Simulated Bank A | <http://localhost:8090> |
| PostgreSQL | `localhost:5433` |

All ports are open to your own computer only, because the stack has no login and known passwords.

### 3. Run the demos

```bash
./scripts/demo.sh
./scripts/demo-failures.sh
```

`demo.sh` creates accounts, makes a payment, retries it, reuses its key with a different amount and attempts an overdraft. It then pays an account at Simulated Bank A, which clears, and one that bank does not have, which is refunded. It stops with an error if a status, state or balance is not the expected one.

`demo-failures.sh` makes the bank lose an answer, lose an instruction and crash, and shows how each payment ends.

`demo-settlement.sh` settles with the bank and then compares its statement with Settle's records. Settlement normally happens once a day at 17:00, so this demo needs a stack with short cycles and a fresh database. The first command deletes the existing books:

```bash
docker compose down -v
SETTLE_CYCLE_LENGTH=20s docker compose up --build
./scripts/demo-settlement.sh    # in a second terminal
```

To see metrics, traces and a dashboard as well, start the stack with a second file. Addresses and explanations are in [Observability](design/observability.md):

```bash
docker compose -f compose.yaml -f compose.observability.yaml up --build
```

Two instances of Settle on one database, with a gateway in front, start with another file ([Several instances](operations/several-instances.md)):

```bash
docker compose -f compose.yaml -f compose.instances.yaml up --build
./scripts/demo-instances.sh    # in a second terminal: one of them is killed
```

You can also break the bank yourself in the [failure lab](http://localhost:8080/console/lab.html).

## Running the tests

```bash
./mvnw verify
```

Docker must be running, because the tests start a real PostgreSQL. See the [testing quickstart](testing/quickstart.md) for running one test.

## Running Settle from an IDE

Start only the database, then run `SettleApplication`:

```bash
docker compose up postgres
```

The default connection already points at `localhost:5433`. For payments to another bank, start `sim-bank-a` too. It would report back to the Settle container, so point it at your machine:

```bash
curl -X PUT http://localhost:8090/admin/settings \
  -H 'Content-Type: application/json' \
  -d '{"settleUrl": "http://host.docker.internal:8080"}'
```

`host.docker.internal` works in Docker Desktop. On Linux, use your machine's address on the Docker network.

## Looking at the database

```bash
psql -h localhost -p 5433 -U settle settle    # password: settle
```

```sql
SET search_path = settle;
SELECT id, state, amount, rejection_reason FROM payment ORDER BY created_at DESC LIMIT 10;
SELECT payment_id, from_state, to_state, cause FROM payment_transition ORDER BY id DESC LIMIT 20;
```

## Configuration

### Ports used by Compose

| Variable | Default | What it moves |
|---|---|---|
| `SETTLE_PORT` | `8080` | Settle |
| `SETTLE_DB_PORT` | `5433` | PostgreSQL. Not 5432, so that it does not clash with one already installed |
| `SIM_BANK_A_PORT` | `8090` | Simulated Bank A |
| `GRAFANA_PORT`, `JAEGER_PORT`, `PROMETHEUS_PORT` | `3000`, `16686`, `9090` | The [observability](design/observability.md) stack |

```bash
SETTLE_DB_PORT=55432 SETTLE_PORT=8081 docker compose up --build
SETTLE_URL=http://localhost:8081 ./scripts/demo.sh
```

### Settle

| Variable | Default | Purpose |
|---|---|---|
| `SETTLE_DB_URL` | `jdbc:postgresql://localhost:5433/settle?currentSchema=settle` | Database connection |
| `SETTLE_DB_USER`, `SETTLE_DB_PASSWORD` | `settle_app` | The application's own role, which cannot edit history |
| `SETTLE_DB_OWNER`, `SETTLE_DB_OWNER_PASSWORD` | `settle` | The schema owner, used only for migrations |
| `SETTLE_DB_LOCK_TIMEOUT`, `SETTLE_DB_STATEMENT_TIMEOUT`, `SETTLE_DB_IDLE_TRANSACTION_TIMEOUT` | `2s`, `30s`, `30s` | How long a connection may wait for a lock, run one statement, or sit idle in a transaction |
| `SETTLE_DB_SOCKET_TIMEOUT` | `35` | Seconds to wait for a database that has stopped answering. Keep it longer than the statement timeout |
| `SETTLE_SIMA_URL` | `http://localhost:8090` | Where Simulated Bank A listens |
| `SETTLE_INSTRUCTION_LIFETIME` | `20s` | How long an instruction may be processed after it is created |
| `SETTLE_REPORT_DEADLINE` | `30s` | How long to wait for a report before asking |
| `SETTLE_MAX_ANSWER_SIZE` | `64KB` | Settle stops reading a bank's answer to an instruction or an enquiry at this size |
| `SETTLE_MAX_STATEMENT_SIZE` | `10MB` | The same for a statement, enough for about 40,000 payments with one bank in one cycle |
| `SETTLE_CYCLE_LENGTH` | empty | Settle every so often, for example `20s`, instead of daily at 17:00 Johannesburg time. For demonstrations |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | empty | Where to send traces, for example `http://localhost:4318`. Empty means nowhere. The simulated bank has it too |
| `SETTLE_TRACE_SAMPLING` | `1.0` | Share of payments traced. The simulated bank has it too |
| `LOGGING_STRUCTURED_FORMAT_CONSOLE` | empty | `ecs` writes logs as JSON. The simulated bank has it too |

The login and token used online are off by default. They are in the [deployment configuration](deployment.md#configuration-reference). The remaining settings, for retries and enquiries, are commented in `settle-core/src/main/resources/application.yaml`.

### Simulated bank

| Variable | Default | Purpose |
|---|---|---|
| `SIM_BANK_CODE` | `SIMA` | The bank's code |
| `SIM_SETTLE_URL` | `http://localhost:8080` | Where it sends status reports |
| `SIM_REPORT_DELAY` | `100ms` (`1s` in Compose) | How long after an instruction it reports |
| `SIM_JOURNAL` | empty (set in Compose) | File that keeps its books across restarts. Empty means memory only |

## Previewing this documentation

The site is built from `docs/` with [MkDocs](https://www.mkdocs.org) and the Material theme.

```bash
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
mkdocs serve    # http://127.0.0.1:8000
```

`site/` is generated and not tracked. Edit `docs/`, never `site/`. A new page needs a line under `nav` in `mkdocs.yml`.

## Troubleshooting

| Problem | Cause and fix |
|---|---|
| `failed to bind host port … address already in use` | Another program has that port. Choose another with the variables above |
| Tests fail with "Could not find a valid Docker environment" | Docker is not running |
| The build stops on the Java version | It needs JDK 25. Check `java -version` and `JAVA_HOME` |
| Payments to `SIMA` stay `UNKNOWN` | Settle cannot reach the simulated bank, or the bank was told to fail. `curl -X PUT http://localhost:8090/admin/behaviour -H 'Content-Type: application/json' -d '{}'` restores it |
| Start-up fails after changing `clock-skew-margin` or `claim-lease` | Both must be long enough for one request to the bank. See [Outbox settings](design/outbox.md#settings) |
| You want to start again with empty books | `docker compose down -v` deletes the database and the bank's journal |
