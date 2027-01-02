# Observability

Phase 9 design: how to see what Settle is doing, and how to follow one payment through it. How fast it is comes next, in [Load testing](load-testing.md).

Three questions, three tools:

| Question | Tool |
|---|---|
| What happened to this payment? | Correlation id in the logs, and the payment's trace |
| Is anything stuck, and is it getting worse? | Metrics, on a dashboard |
| Where does the time go? | Traces and latency percentiles |

## Try it

```bash
docker compose -f compose.yaml -f compose.observability.yaml up --build
./scripts/demo.sh
```

| Service | Address | Shows |
|---|---|---|
| Grafana | <http://localhost:3000/d/settle> | The Settle dashboard |
| Jaeger | <http://localhost:16686> | Traces. Choose service `settle-core`, operation `http post /payments` |
| Prometheus | <http://localhost:9090> | The raw metrics |

None of the three asks for a login, so they listen on your own machine only. Without the second file nothing changes: Settle starts as before, keeps its metrics to itself and sends traces nowhere.

## One id for everything about a payment

A client may send a `Correlation-Id` header with a payment. If it does not, or the value is not 1 to 64 letters, digits, dots, dashes or underscores, Settle makes one up. The response returns it, and `GET /payments/{id}` shows it as `correlationId`.

The id is stored with the payment. That matters because much of the work on a payment happens long after the request, in another thread, or in another process after a crash:

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Settle
    participant D as PostgreSQL
    participant B as Bank
    C->>S: POST /payments (Correlation-Id)
    S->>D: payment + outbox event + correlation id + trace context
    S-->>C: 202
    Note over S: a crash here loses nothing, not even the trace
    S->>D: claim the event, read both back
    S->>B: instruction (Correlation-Id, traceparent)
    B-->>S: 202
    B->>S: status report (Correlation-Id, traceparent)
    S->>D: payment cleared
```

Every step puts both the correlation id and the payment id on its log lines, including the simulated bank's lines and lines from enquiries, repairs and reconciliation. For a status report Settle uses the payment's stored id, not the header, because a bank that crashed may have forgotten it.

## Logs

Logs are plain text by default, with the correlation id and trace id in brackets. `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs` turns each line into one JSON object with `correlationId`, `paymentId` and `traceId` as fields. `compose.observability.yaml` does that.

```bash
docker compose logs --no-log-prefix settle-core sim-bank-a | grep <correlation id>
```

## Traces

One payment is one trace, across both applications:

![A trace of one payment through Settle and the simulated bank](images/trace.png)

The submission stores its W3C trace context (`traceparent`) in the payment's row. The relay, the resolver and a restarted Settle continue that trace instead of starting their own. In the picture, the gap of one second is the bank thinking.

Traces are sent only if `OTEL_EXPORTER_OTLP_ENDPOINT` is set. `SETTLE_TRACE_SAMPLING` is the share of payments traced, `1.0` by default. A trace is complete or absent, never partial, because each step follows the decision made for the first one.

## Metrics

`GET /actuator/prometheus`, on Settle and on the bank. When the [operator login](../deployment.md) is on, Settle asks for it here too, and the bank for the token that it shares with Settle. `compose.observability.yaml` gives Prometheus both, so it also works together with `compose.login.yaml`. The targets are at <http://localhost:9090/targets>.

![The Settle dashboard after two short load tests](images/dashboard.png)

| Metric | Meaning |
|---|---|
| `settle_payments_in_flight{state}` | Payments waiting on another bank |
| `settle_payments_in_flight_oldest_seconds` | Age of the oldest one |
| `settle_outbox_pending`, `settle_outbox_lag_seconds` | Instructions not acknowledged yet, and how long the oldest has waited |
| `settle_outbox_dead_letters` | Instructions given up on whose payment is still open |
| `settle_status_reports_unreviewed_conflicts` | Contradictory reports nobody has looked at |
| `settle_reconciliation_open_exceptions` | Differences with a bank's statement nobody has resolved |
| `settle_reconciliation_refused_statements` | Statements Settle could not use, with no usable one since |
| `settle_settlement_unconfirmed_cycles` | Closed cycles that the central bank has not confirmed |
| `settle_http_requests_refused_total` | Requests above the [limits for an address](../operations/access.md#limits-for-each-address) |
| `settle_payment_transitions_total{from,to}` | Every change of state |
| `settle_payment_outcome_seconds{outcome}` | Time from submission to `CLEARED` or `REVERSED` |
| `settle_payment_submit_seconds{type}` | Time to accept a payment, on-us and off-us |
| `settle_participant_call_seconds{bank,operation,result}` | Every call to another bank |
| `settle_status_reports_total{result}` | Reports applied, repeated, ignored or contradictory |
| `settle_incoming_instructions_total{result}` | Payments from other banks: `CREDITED`, `REJECTED`, `REPEATED` (the first answer was given again) or `REUSED_ID` |
| `settle_idempotency_replays_total` | Requests answered with an earlier response |
| `settle_db_transaction_retries_total` | Transactions repeated after a deadlock or serialization failure |
| `settle_job_running_seconds{job}` | How long the current run of a background job has taken; 0 between runs. The jobs are `outbox`, `resolution`, `settlement`, `reconciliation` and `clock` |
| `settle_job_since_success_seconds{job}` | How long ago a run of the job last ended without an error |

Spring adds its own, such as `http_server_requests_seconds` and `hikaricp_connections_pending`.

What deserves an alert, in this order: `settle_status_reports_unreviewed_conflicts > 0`, `settle_outbox_dead_letters > 0`, and `settle_payments_in_flight_oldest_seconds` or `settle_outbox_lag_seconds` growing for minutes. The first two always need a person. So does `settle_reconciliation_refused_statements > 0` that lasts longer than a few minutes: that bank is not being reconciled. The same holds for `settle_settlement_unconfirmed_cycles > 0`: the banks have not been paid. `settle_job_running_seconds > 30` means that a job hangs or is catching up, and `settle_job_since_success_seconds > 60` that it hangs or fails every time. No alerts are configured.

## Background jobs

`GET /actuator/health/jobs` says whether a background job has been running, or failing every time, for longer than `settle.jobs.overrun-after` (30 s):

```json
{"status": "DEGRADED", "components": {"backgroundJobs": {"status": "DEGRADED",
  "details": {"overrunAfterSeconds": 30, "overrunningForSeconds": {"settlement": 42}, "failingForSeconds": {}}}}}
```

It answers `503` then, and `200` otherwise, so an uptime monitor can watch it. `/actuator/health` says `DEGRADED` as well, but with `200`, so that a host does not restart Settle for a job that is catching up. Read the status, not only the code. Each job has its own thread, so the others go on ([ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md)).

It shows a run that does not end and a job whose runs all fail. A single cycle or bank that fails while the rest of the run succeeds is in the log and in the backlog metrics. The `clock` job goes on counting when the database is away, so it does not count as failing.

## Decisions

- **Backlog is read from the database, events are counted in memory.** Counters kept in memory start again at zero after a restart. That is fine for a rate, but not for "how many payments are stuck", so those numbers come from a query, at most once every five seconds however often they are read.
- **Counted after commit.** A transition that is rolled back never happened, and is not counted.
- **The trace context is a column, not only a header.** A header cannot survive a crash. See [ADR-0012](../adr/0012-trace-context-stored-with-the-payment.md).
- **Observability knows no business module.** The architecture test enforces it. Nothing in it can change a payment.

## Limits

- SQL statements are not traced one by one.
- A bank that restarts before reporting starts a new trace for that report. Settle still logs the report under the payment's own correlation id.
- A repeated request with the same idempotency key keeps the payment's first correlation id. The repeat has its own id in the response header.
- With [several Settle instances](../operations/several-instances.md), each reports the same backlog. The dashboard takes the maximum, not the sum.
- Jaeger keeps traces in memory and loses them when it stops.
