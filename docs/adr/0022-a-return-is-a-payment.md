# ADR-0022: A return is a payment

- **Status:** Accepted
- **Date:** 2027-01-01
- **Implementation:** V34 and `ReturnIncoming`, covered by `ReturnIncomingTest`

## Context

A bank sometimes sends money to the wrong customer. Until now nobody could send it back with a reference to the original, and the customer had to make a new payment by hand. Real systems have a message of their own for it (pacs.004).

## Decision

**An operator returns an incoming payment by making an ordinary payment to the account it came from, for the whole amount, and Settle records which incoming payment it returns.**

- **It is a payment like any other.** It has an outbox event, an expiry, enquiries and a refund on evidence. If the bank turns the return down, the customer has the money again, by the rules that already exist for every payment.
- **At most one return can succeed.** A new one is possible only after an earlier one was rejected or reversed. Both states are final, so a return that failed cannot succeed later. The database checks this under a lock on the incoming payment, and also that the money goes to where it came from (invariant I4).
- **The original stays as it was.** An incoming payment that was credited and settled did happen. The return is a second fact beside it.
- **It needs the customer's balance.** If the money has been spent, the payment is rejected with `INSUFFICIENT_FUNDS` and nothing moves. Settle does not overdraw a customer for another bank's mistake.
- **Only an operator can do it**, with a reason and an `Idempotency-Key`.

## Alternatives considered

- **Reverse the ledger entry of the credit.** It looks simple and is wrong: the bank's own books would still say that it paid, and after the cut-off it did pay. Money has to travel back as it came.
- **A new kind of message with its own states.** That is what real systems do. Here it would repeat the whole lifecycle of a payment, with its timeouts, duplicates and crashes, and every rule would exist twice.
- **Let the bank ask for the money.** A recall needs the customer's consent and a way to answer. It is a process between people, and the return at its end is the part built here.

## Consequences

- A return takes part in netting. It is an outgoing payment of the cycle in which it clears.
- Returning a part of the amount is not possible.
- The receiving bank sees an ordinary payment whose reference begins with "Return of".
