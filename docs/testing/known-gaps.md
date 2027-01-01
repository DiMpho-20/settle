# Known gaps

Weaknesses that were found and what became of them. **Resolved** means that the weakness is gone and a test would notice if it came back. **Partially resolved** means that a part remains, which is described. **Still outstanding** means that nothing has been done about it yet.

| Gap | Priority | Status |
|---|---|---|
| [A bank's answer can be very large](#large-answers) | P2 | Resolved |
| [Many refunds to one locked customer](#many-refunds-to-one-locked-customer) | P3 | Resolved |
| [Old idempotency keys](#old-idempotency-keys) | P3 | Resolved |
| [Refused statements hold up later ones](#refused-statements) | P2, R-15 | Resolved |
| [A flood of requests ends the process](#a-flood-of-requests) | P1 | Resolved |
| [Vulnerable dependencies](#vulnerable-dependencies) | P1 | Partially resolved |
| [A bank that only answers with errors](#a-bank-that-only-answers-with-errors) | P3 | Still outstanding |
| [A credited payment cannot be returned](#returning-a-credited-payment) | P3 | Still outstanding |
| [Nothing limits what a bank owes](#what-a-bank-owes) | P3 | Still outstanding |
| [Many locked customers at once](#many-locked-customers-at-once) | P3 | Still outstanding |
| [Nothing is ever deleted](#nothing-is-ever-deleted) | P3, R-24 | Accepted on purpose |
| [Upgrading without a stop](#upgrading-without-a-stop) | P3 | Still outstanding |
| [Jobs that fail quickly](#jobs-that-fail-quickly) | P3 | Still outstanding |
| [The keep-awake ping is not watched](#keep-awake-ping) | P3 | Still outstanding |

## Resolved

### Large answers

**Was:** Settle limited how long a bank's answer may take, but not how large it may be. A bank that sends fast could make Settle hold a large answer in memory.

**Now:** `LimitedBody` stops reading at `settle.switch.max-answer-size` (64 KB) or, for a statement, `max-statement-size` (10 MB), and closes the connection. The whole answer is then discarded, whatever its status said. The payment's outcome stays unknown and is asked for again. A statement is refused whole, so no part of it is ever reconciled, and operators see it.

**Tests:** `AnswerSizeTest`, `OffUsRoutingTest`, `ReconciliationTest`, `AttemptOutcomeMigrationTest`.

### Many refunds to one locked customer

**Was:** six rejections at the same moment for one customer whose account is locked took all six places for money in transit. For up to 2 s, payments to other banks were turned away.

**Now:** at most three refunds to one customer are in progress at once, and they are counted before they take a place for money in transit. A refund or payment that has such a place waits for the customer's row for 0.5 s instead of 2 s. A refund that gives up is rolled back whole. The bank sends its report again, or Settle asks again, and the refund is then made once.

**Tests:** `LockContentionTest`, with six and more refunds to one locked customer, and with refunds to two of them. Both tests failed before the change.

### Old idempotency keys

**Was:** keys stored before migration V14 kept a weaker fingerprint, under which two different requests could look the same.

**Now:** a request with such a key is also compared with the payment the key made. The payment holds every field of the original request, so nothing has to be guessed and no stored data was changed. If a key led to no payment, only the old fingerprint can decide. No money moved in that case.

**Tests:** `IdempotencyApiTest`.

### Refused statements

**Was:** a statement that cannot be used was refused, and only the log said so. That bank's later statements waited without anyone being told.

**Now:** each refusal is stored with its reason and shown to operators. Later statements are fetched and compared meanwhile, and the refused one is asked for again at growing intervals ([how](../design/settlement.md#refused-statements)).

**Tests:** `ReconciliationTest`, `StatementMatcherTest`, `MetricsTest`.

### A flood of requests

**Was:** Settle accepted any number of connections. Thousands of requests at once, while the database was away, used up its memory, and it did not recover when the database was back. No money was at risk, because nothing had been committed, but Settle needed a restart. The chaos runs in both directions found it.

**Now:** at most 1,000 connections are held at a time ([why this number](../design/limits-explained.md#many-requests-at-once)). The simulated bank also sends at most 32 requests at once, with growing pauses.

**Remains:** one caller can still take all of them. A deployment on the internet needs a limit for each address in front of Settle.

**Tests:** `FloodTest`, which failed before the change.

## Partially resolved

### Vulnerable dependencies

**Was:** no version in use had been checked against published vulnerabilities.

**Now:** libraries, documentation tools and all container images have been scanned. Two things were fixed, and a weekly CI job repeats the scan. What was checked, what was found and why some findings stay is in [Dependency security](dependency-security.md).

**Remains:** findings without a fix, findings in images that others publish, and components that no scanner here can check.

## Still outstanding

### A bank that only answers with errors

A bank that sends no statement at all for a period, only errors, still holds up its own later statements. Settle cannot tell a bank that is down for a minute from one that will never answer. Other banks are not affected.

### Returning a credited payment

A bank that sent money by mistake cannot ask for it back, and a customer cannot send it back with a reference to the original. Real systems have messages for both. In Settle the customer would make a new payment.

### What a bank owes

Settle's customer has the money at once, and the sending bank pays at the cut-off. Nothing limits how much a bank can owe until then, and nothing happens if it does not pay. Real systems ask for a deposit or set a cap.

### Many locked customers at once

The limits work for each customer. If about eight or more different customers are locked at the same moment, their payments and refunds can still take all six places for money in transit for a short time, and others can get `503`. Repeating the request is safe. PostgreSQL ends a wait after seconds, so it needs somebody to hold many rows on purpose. A lower wait would turn ordinary queues into errors.

### Nothing is ever deleted

Payments, messages, attempts, outbox events and idempotency keys stay forever. Each is evidence of what was done and why, and a repeated request finds its answer however late it comes. The queries that run all the time read partial indexes that hold only unfinished work, so they do not slow down as finished rows add up. A real bank would archive after the years its law requires. Only sessions are removed, soon after they end.

### Upgrading without a stop

[Several instances](../operations/several-instances.md) make it possible to replace one while the other works. The migrations have not been tested with an older version still running, so an upgrade means a short stop.

### Jobs that fail quickly

`/actuator/health/jobs` notices a run that does not end. A job whose every run fails at once shows only in the log and in the backlog metrics ([ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md)). A metric for the time since the last successful run would cover it.

### Keep-awake ping

The ping that keeps free hosting awake (`settle.switch.keep-awake-interval`, off by default) has a scheduler of its own, and the health check does not watch it. It moves no money, and its calls have the same deadline as all others.
