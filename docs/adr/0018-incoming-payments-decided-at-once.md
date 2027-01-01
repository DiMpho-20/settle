# ADR-0018: An incoming payment is decided at once, and expiry makes silence safe

- **Status:** Accepted
- **Date:** 2026-12-31
- **Implementation:** complete and covered by tests, see [Verification](#verification)

## Context

Other banks can pay Settle's customers. Settle is now on the side of the problem that it otherwise only talks to: the sending bank may get no answer, and must neither pay twice nor lose the money. What Settle answers, and what it promises when it is asked later, decides whether that bank can be right.

## Decision

**Settle decides an instruction in the request that brings it, in one transaction.** The checks, the credit, the settlement cycle, the audit record and the answer commit together or not at all. There is no "received, not decided yet".

- **One decision for each bank and message id.** The same message again gets the first answer, whether it was a credit or a rejection. The same id with other content gets `409`, and the content is kept for a person.
- **One credit for each bank and reference.** A bank that lost track may send the payment in a new message. The reference (end-to-end id) shows that it is the same payment. A reference that was *rejected* may be used again, because no money moved.
- **An instruction that arrives at or after its expiry is never credited.** So once it has expired, "never received" is final, and the sending bank can leave the money with its customer. An enquiry first waits for a copy of the message that is being decided at that moment. This is the promise Settle relies on when it is the sender ([ADR-0009](0009-refund-only-on-evidence.md)), kept in the other direction.
- **What the bank owes is an asset account for each bank** (`DUE-FROM-SIMA-ZAR`), apart from what Settle owes it. Settlement nets the two in one entry.
- **The database enforces it:** unique indexes for the message, the reference and the ledger entry, and a trigger that lets a decided payment only become settled.

## Alternatives considered

- **Accept first, decide in the background,** as real instant payment systems often do. It gives short answers under load, and room for checks that take time. Here it would add a state, a queue, a report to deliver and all the failures of that delivery, for a decision that takes a few milliseconds.
- **Reuse the `payment` table.** Both are payments, but they share almost nothing: there is no payer account, no key of a client, no outbox event and no unknown outcome. Rules such as "an accepted payment has an outbox event" would get exceptions, and the rules that protect money would become harder to read.
- **Recognise repeats by amount, account and time.** Two people can pay the same amount to one account within a second. Only the sender knows what is a repeat, so it has to say so.
- **Treat a used reference as the same payment and answer "credited".** The bank would be told that a second message was paid, and might book it twice. A rejection with `AM05` (duplication) names the message that was credited.
- **One account for both directions.** Its balance would already be the net amount. It would no longer show what each side owes, and an error in one direction could hide behind the other.

## Consequences

- The sender's rules are simple: repeat the same message until there is an answer or it has expired, then ask. That works without knowing anything about Settle's state.
- **Delivery is at least once, and the effect happens once.** Nothing here delivers a message exactly once.
- The customer has the money before the bank pays for it at the cut-off. If a bank fails in between, Settle carries the loss. Real systems limit this with deposits or caps, which Settle does not have.
- What a bank owes is one row for all of its payments, so incoming payments from one bank queue at it, like payments in transit do. They share the same limit on connections ([ADR-0014](0014-every-wait-for-the-database-is-bounded.md)).
- A credited payment cannot be returned. The bank has to ask for the money in another way, and Settle's customer would have to make a payment.
- Clock differences matter to the sender only. Settle compares the expiry with its own clock, and the bank waits for a margin before it asks.

## Verification

| Part of the decision | Test |
|---|---|
| Same message, one after the other and at once: one credit, one answer | `ReceiveInstructionTest`, `TwoInstancesTest` |
| One reference in many messages at once: one credit | `ReceiveInstructionTest` |
| Other content under a used id is refused and kept | `ReceiveInstructionTest` |
| The expiry counts to the instant, and an enquiry waits for a decision in progress | `ReceiveInstructionTest` |
| A crash before the commit leaves nothing, and the repeated message is credited | `ReceiveInstructionTest`, `ChaosTest` |
| The database refuses changes, whatever the code does | `IncomingPaymentRowProtectionTest` |
| Net positions, and statements in both directions | `SettlementTest`, `ReconciliationTest` |
| The sending bank repeats, asks, and goes on after a restart | `PaymentSenderTest` |
| Each of these protections is needed | `scripts/check-safeguards.py` |
