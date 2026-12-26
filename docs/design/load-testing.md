# Load testing

How fast Settle is, where it stops, and why. Throughput is not the goal of this project, correctness is. So each test ends by checking the books.

## Method

[k6](https://k6.io) sends payments to the public API of the packaged application, with `scripts/load-test.sh`:

```bash
docker compose up --build
./scripts/load-test.sh                                    # about 10 minutes
WORKLOADS=on-us DURATION=10s ./scripts/load-test.sh       # a quick look
```

It makes many thousands of payments, so use a database you do not mind filling.

| Workload | What it does | What it stresses |
|---|---|---|
| `on-us` | Transfers between random pairs of 200 accounts | The whole path, with little waiting for locks |
| `hot` | Every transfer is paid from one account | One locked row |
| `off-us` | Random accounts pay an account at the simulated bank | Outbox, calls to the bank, status reports |

Each workload is measured in two ways:

1. **32 clients without a pause**, each waiting for its answer before sending the next payment. This finds the limit. Its latency mostly says how long the queue was.
2. **A fixed number of payments per second**, whether or not earlier ones have finished. This gives honest latency, because a slow answer does not reduce the load that follows it.

A warm-up comes first and is not counted. Every request has its own idempotency key.

## Results

Run on 2026-12-26 on one cloud machine: 4 virtual CPUs (Intel Xeon, 2.30 GHz), 15 GB RAM, JDK 25, PostgreSQL 18.7 with default settings. The load generator, Settle, the bank and the database all shared it. Traces were not exported.

| Workload | Load | Payments/s | Median | p95 | p99 | Slowest | Failed |
|---|---|---|---|---|---|---|---|
| on-us | 32 clients, no pause | 1000 | 31 ms | 45 ms | 58 ms | 129 ms | 0 |
| on-us | 500/s arriving | 500 | 4.3 ms | 7.6 ms | 14 ms | 44 ms | 0 |
| on-us | 800/s arriving | 800 | 6.7 ms | 25 ms | 63 ms | 123 ms | 0 |
| hot | 32 clients, no pause | 417 | 61 ms | 115 ms | 483 ms | 1921 ms | 0 |
| hot | 208/s arriving | 208 | 4.1 ms | 4.7 ms | 6.6 ms | 18 ms | 0 |
| hot | 333/s arriving | 333 | 4.3 ms | 6.8 ms | 13 ms | 116 ms | 0 |
| off-us | 32 clients, no pause | 229 | 116 ms | 325 ms | 464 ms | 872 ms | 0 |
| off-us | 114/s arriving | 114 | 5.6 ms | 9.6 ms | 16 ms | 37 ms | 0 |
| off-us | 156/s arriving * | 156 | 6.2 ms | 20 ms | 36 ms | 129 ms | 0 |
| off-us | 183/s arriving | 183 | 14 ms | 35 ms | 60 ms | 134 ms | 0 |

For a payment to another bank, the answer to the request is only the start. This is the time until it is `CLEARED`, one second of which the simulated bank takes on purpose:

| Load | Payments | Cleared | Median | p95 | p99 |
|---|---|---|---|---|---|
| 114/s arriving | 3421 | 3421 | 1.01 s | 1.02 s | 1.03 s |
| 156/s arriving * | 4681 | 4681 | 1.01 s | 1.11 s | 1.27 s |
| 183/s arriving | 5491 | 5491 | 5.48 s | 8.54 s | 8.76 s |

\* From a separate run on a fresh database, to find where the queue starts.

After the main run the database held 134,646 payments, and `--check-invariants` found nothing wrong.

## What the numbers say

1. **Waiting for one row is what limits Settle.** Transfers from a single account reach 42% of the throughput of transfers between many. This is the price of [ordered row locks](concurrency-experiments.md): nobody fails, everybody queues.
2. **Payments to other banks are such a case.** All of them pass through one in-transit account per currency, twice: when they are accepted and when they clear. The hot-account limit of about 417 postings a second, divided by two, is close to where they stop. PostgreSQL showed the same during the test: the sessions that waited were waiting for that row's lock.
3. **Accepting is faster than finishing.** At 183 a second every request was answered within 134 ms, yet the time to clear grew from one second to more than five. Someone who watched only the latency of the API would have called this healthy. The measure that shows it is `settle_payment_outcome_seconds`, on the [dashboard](observability.md#metrics).
4. **More database connections do not help.** With 30 instead of 10, off-us throughput was no better: more sessions waited for the same row.
5. **Overload does no harm to the books.** Payments wait, but none failed, none was lost and no balance was wrong.

The comfortable limit on this machine is therefore about 150 payments a second to other banks.

## What would raise the limit

Split the in-transit account into several, for example one per bank or a fixed number per currency, chosen by payment id. Postings to different parts would not wait for each other, and the account's balance would be their sum. The invariant checks would need to know about it. It is not built, because nothing here needs more than the present limit.

## Limits of this test

- Everything shared four CPUs. On separate machines Settle would have more CPU, but each lock would be held for longer, because the database would be a network trip away.
- Each load ran for 30 seconds. That does not show what a database with millions of payments does.
- One bank, one currency, one Settle process, and no faults. What happens under faults is the subject of [chaos testing](chaos-testing.md).
- Not run in CI: shared runners are too uneven for numbers to be compared.
