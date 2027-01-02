# When the other bank does not answer

Phase 5 design: what Settle does when it cannot tell whether an off-us payment happened. The happy path is in [off-us-payments.md](off-us-payments.md); the refund rule is recorded as [ADR-0009](../adr/0009-refund-only-on-evidence.md).

## The rule

**A timeout says nothing about the payment.** The instruction may have been lost, or the bank may have credited the beneficiary and only its answer was lost. Refunding the payer in the second case pays the same money twice. So a payment ends only on evidence from the beneficiary's bank:

| Evidence | Outcome |
|---|---|
| `ACSC`, reported or in answer to an enquiry | `CLEARED` |
| `RJCT`, reported or in answer to an enquiry | `REVERSED` |
| "Never received", **asked after the instruction expired**, from a bank that never showed it had the instruction | `REVERSED`, reason `NOT_RECEIVED` |
| `PDNG`: received, not decided | `ROUTED`, keep waiting |
| Timeout, dropped connection, error response, unreadable, incomplete or too large answer | none; ask again later |

The invariant checker verifies this for every payment in the database (P5). When the bank cannot be brought to give evidence, an operator may decide instead, once the instruction can no longer arrive; that is recorded with a name and a reason ([outbox.md](outbox.md#what-operators-can-do)).

## Why "never received" needs an expiry

"I have not received it" is only true at the moment it is said. An instruction delayed in the network can arrive a second later and be credited, after Settle has refunded the payer.

Each instruction therefore carries an `expiryDateTime` (20 s after it is created, or `settle.resolution.instruction-lifetime`; a run of the failure lab stores a shorter one with its payment). The receiving bank must reject an instruction that first arrives at or after that instant (`RJCT`, `TM01`). Once it has passed, "never received" also means "never will be". Because the two banks' clocks differ, Settle adds a margin (5 s) before it believes the answer. The time that counts is when the question was asked, not when the answer came.

Four more conditions keep weak evidence out:

- A `404` counts only if its body names the instruction asked about. A wrong URL or a proxy also answers `404`.
- An answer counts only if its text can be stored. One with control characters, other than line breaks and tabs, is unreadable, as it is in a status report or a statement.
- An answer counts only if all of it arrived in time. A bank that sends `404`, or `202`, and then goes silent has not answered: after the request timeout Settle closes the connection and records a timeout ([ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md)).
- An answer counts only if it is not too large. Settle stops reading at 64 KB (`settle.switch.max-answer-size`), closes the connection and records `TOO_LARGE`, also without the status.
- If the bank acknowledged the instruction, or ever reported on it, and later says it never received it, its statements contradict each other. Settle does not pick one: the payment stays `UNKNOWN` and is shown to operators.

## How a payment is resolved

```mermaid
sequenceDiagram
    autonumber
    participant S as Settle
    participant B as Beneficiary bank
    S->>B: POST /instructions (expires at T)
    Note over S: no usable answer: ACCEPTED → UNKNOWN
    loop until there is evidence (waits 3 s, 6 s, 12 s … 60 s)
        S->>B: GET /instructions/{messageId}
        B-->>S: status report, "never received", or nothing
    end
    Note over S: CLEARED or REVERSED, with its ledger entry
```

Meanwhile the outbox relay keeps resending the same instruction until it expires ([outbox.md](outbox.md#retries-and-dead-letters)). If the bank acknowledges a resend, the payment goes back to `ROUTED`.

A payment enters `UNKNOWN` when:

- the send did not end in a 2xx. Settle does not try to tell a refused connection from a dropped one: the way out is the same, and a wrong guess would cost money;
- it is `ROUTED` and no final report came within the report deadline (30 s);
- it is `ACCEPTED` with a stored instruction but no recorded outcome after 30 s, because Settle stopped while sending.

The `PaymentResolver` runs every second. It claims due payments with `FOR UPDATE SKIP LOCKED` and sets their next check in the same short transaction. That is also the claim: if Settle dies mid-enquiry, the payment comes due again. No transaction is open while Settle waits for a bank.

An answer goes through the same handler as a report the bank sends by itself, and carries the same message id. If both arrive, the second is a duplicate (M2). Ids are kept apart by bank. A second report under a used id is a duplicate only if it says the same about the same payment; otherwise it is kept as a conflict, because the bank may have meant another payment.

`payment.next_check_at` drives all of this. A `CHECK` constraint requires it exactly while a payment is `ACCEPTED`, `ROUTED` or `UNKNOWN`, so the database rejects a payment that waits on another bank with nobody due to look at it.

## What operators see

- `GET /ops/unresolved-payments?olderThanSeconds=60`: payments still in flight, oldest first, with the last delivery and enquiry outcome, the next check and a plain explanation.
- `GET /ops/conflicting-reports`: reports that contradicted a final outcome (`ACSC` after a reversal, `RJCT` after clearing). Also reports whose id the bank had used for other content, and reports whose two references name different payments. They change nothing, are stored with outcome `CONFLICT`, and need a person. A review can be recorded against each.

Instructions Settle gave up on, and the actions operators can take, are in [outbox.md](outbox.md#what-operators-can-do).

## Making the bank misbehave

`PUT /admin/behaviour` on the simulator applies to every instruction received until it is changed. `{}` restores good behaviour. The settings are deliberate rather than random, so a scenario reproduces exactly; random mixes belong to the Phase 7 chaos runs.

| Field | Effect |
|---|---|
| `instructionFault: "LOSE"` | The instruction never reaches the bank; the caller times out |
| `instructionFault: "WITHHOLD_ACK"` | Processed, but the acknowledgement comes too late |
| `instructionFault: "STALL_ANSWER"` | Processed; the status and half of the acknowledgement arrive, and the rest only after `holdMillis` |
| `instructionFault: "ARRIVE_LATE"` | Reaches the bank only after `holdMillis` |
| `instructionFault: "CRASH_BEFORE_PROCESSING"`, `"CRASH_AFTER_PROCESSING"` | The process halts at that point |
| `instructionFault: "UNAVAILABLE"` | The bank answers instructions with `503` and takes none |
| `processingMillis` | Takes this long to decide; reports `PDNG` meanwhile |
| `rejectReason` | Rejects everything with this reason |
| `reportCopies` | Sends each final report this many times; `0` sends none |
| `reorderReports` | The `PDNG` report arrives after the final one |
| `contradictReport` | A second report claims the opposite outcome |
| `enquiriesUnavailable` | Enquiries get `503` |
| `recoverAfterMillis` | After this time the bank behaves as it usually does, by itself |
| `statementFault` | Statements are wrong or unavailable ([settlement](settlement.md#trying-it)) |

`PUT /admin/behaviour/references/{reference}` takes the same settings for payments with that reference only, for 15 minutes. The failure lab uses it.

The faults affect the network and the process, never the bank's books. With `SIM_JOURNAL` set, the bank writes every instruction and decision to a file before acting on it and recovers from that file after a crash. Compose does this. Without it, a restarted bank has forgotten what it booked: `GET /about` says so (`keepsBooks`), and a statement for a period that began before the restart gets `410`.

## Limits

- **The rule trusts the bank to honour expiry** and assumes clocks within the margin. A bank that breaks either can cause a double payment, which surfaces as a conflicting report and in [reconciliation](settlement.md#matching).
- Instructions sent before migration V10 have no expiry, so "never received" never reverses them.
