# Reliable messaging: the outbox

Phase 6 design: how an accepted payment always reaches the beneficiary's bank, or ends where a person can see it. The choice of an outbox over a broker is [ADR-0006](../adr/0006-postgres-outbox-no-broker.md); what happens when the bank does not answer is in [failure-handling.md](failure-handling.md).

## The problem

Accepting a payment is a database commit. Telling the bank is an HTTP call. No transaction covers both:

- commit, then send: a crash in between leaves the payer debited and the bank never told;
- send, then commit: a crash in between pays the beneficiary for a payment that does not exist.

## The mechanism

The transaction that accepts a payment also inserts an `outbox_event` row: "send this payment's instruction". Either both commit or neither does (M1). A deferred constraint trigger makes the database refuse an accepted off-us payment without one, so new code cannot forget it.

```mermaid
sequenceDiagram
    autonumber
    participant P as Payments
    participant DB as PostgreSQL
    participant R as Relay
    participant B as Beneficiary bank
    Note over P,DB: Transaction 1: ledger entry, ACCEPTED, outbox event
    P->>DB: commit
    Note over R,DB: Transaction 2: claim the event
    R->>DB: FOR UPDATE SKIP LOCKED, attempts + 1, due again in 5 s
    R->>B: POST /instructions (no transaction open)
    B-->>R: 202, or nothing
    Note over R,DB: Transaction 3: result on the event and the payment
    R->>DB: DELIVERED and ROUTED, or UNKNOWN and a later retry
```

The relay polls twice a second. It is also called right after each commit, which only saves the wait: if that call is lost, the poll finds the event.

**Claiming.** `SKIP LOCKED` lets several relays run at once without waiting for each other or taking the same event. Claiming moves the event's due time forward by a lease (5 s, longer than one send can take: a send ends after 2 s, whether or not the bank has finished its answer, [ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md)). A relay that dies simply lets the lease run out. No lock is held during the HTTP call.

**A slow relay cannot overwrite a newer result.** Each claim increments `attempts`, and a result is stored only if `attempts` still has the value that claim returned.

**At least once, applied once.** If Settle dies after the bank answered but before recording it, the instruction is sent again. The message id, body and expiry are created and stored at the first send and never change, so the bank recognises the repeat. In the other direction, each status report is recorded by message id in the transaction that applies it (M2).

The instruction is built at the first send rather than when the payment is accepted, because it carries a 20 second expiry. Built earlier, it would already be expired after a longer outage of Settle.

## Crash by crash

| Settle stops | Left in the database | Afterwards |
|---|---|---|
| Before transaction 1 commits | nothing | The client's retry with the same key pays once |
| After transaction 1 | event due | Relay sends it |
| After claiming, before sending | event leased | Sent when the lease runs out |
| After the bank answered, before that is stored | event leased | Sent again under the same message id; the bank ignores the repeat |
| After the attempt is stored, before the event is finished | event leased, attempt `DELIVERED` | Finished without sending |
| While applying a status report | nothing from that report | The bank's redelivery, or an enquiry, applies it once |

`CrashBetweenStepsTest` has a test for each row.

## Retries and dead letters

A failed send moves the payment to `UNKNOWN`, because the bank may have it. Settle then does two things at once: it keeps resending (after 1 s, 2 s, 4 s, then every 5 s) and it asks the bank what happened. Whichever gives an answer first decides.

An event becomes a dead letter (`DEAD`) when:

- its instruction has expired, or would before the next attempt. The bank would refuse it. A fresh instruction with a later expiry could be paid as well as the first one, so Settle never makes one. The payment is then resolved by enquiry and normally refunded;
- it failed 10 times. With the default settings expiry comes first, so this catches instructions that cannot be built or sent at all, such as an unusable bank address.

A payment that was never sent stays `ACCEPTED`: nothing is unknown about it. Once the cause is fixed it can be retried. If no instruction was ever written for it, an operator can also refund it at once.

## What operators can do

| Endpoint | Purpose |
|---|---|
| `GET /ops/dead-letters` | What Settle stopped trying to deliver, why, and the payment's state now |
| `POST /ops/dead-letters/{eventId}/retry` | Queue it again |
| `POST /ops/payments/{id}/resolution` | End an `UNKNOWN` payment: `"outcome": "CLEARED"` or `"REVERSED"` |
| `GET /ops/conflicting-reports` | Reports that contradict a final outcome, with their review |
| `POST /ops/conflicting-reports/{messageId}/review` | Record that someone has dealt with it |
| `GET /ops/payments/{id}/actions` | What people did to this payment |

Every `POST` needs an `operator` and a `reason`. They are stored in the append-only `operator_action` table, in the transaction that performs the action. An action that would be unsafe is refused with `409` and changes nothing:

- a retry, if the instruction has expired or the payment has already ended;
- a resolution, unless the payment is `UNKNOWN` and its instruction can no longer arrive (expiry plus the clock margin). Refunding earlier could pay the money twice. The exception is a payment that Settle gave up on before it wrote an instruction: no bank has heard of it, so `REVERSED` is allowed at once and `CLEARED` never. From then on the database refuses an instruction for it.

A resolution posts the same ledger entries as an automatic one. Reviewing a conflict moves no money: the payment already has a final outcome, and correcting it takes a new payment, which is a later extension.

## Settings

Under `settle.outbox`: `poll-interval`, `claim-lease`, `first-retry-delay`, `max-retry-delay`, `max-attempts`, `batch-size`, `enabled`. Settle refuses to start if the lease is not longer than `settle.switch.request-timeout`, or if `settle.resolution.clock-skew-margin` is shorter than it. That timeout is for the whole call, to the last byte of the answer.

## Limits

- **One person decides.** With a [login](../deployment.md) the operator's name is the one that signed in. Without one it is what the caller claims. A real system would also require a second person for a refund.
- **An operator can be wrong.** If they refund a payment the bank did credit, the bank's later report is stored as a conflict, but the money has been paid twice.
- **One slow bank delays retries to others.** A poll waits for its whole batch, so it can take up to the request timeout. New payments are not affected, because their first send does not wait for a poll. Neither are enquiries, settlement and reconciliation, which have schedulers of their own ([ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md)).
- Events are kept forever. Dead letters and the outbox lag are [metrics](observability.md#metrics), but nothing raises an alert yet.
