# ADR-0009: Refund an unacknowledged payment only on evidence, using instruction expiry

- **Status:** Accepted
- **Date:** 2026-12-22

## Context

When a send times out, Settle does not know whether the beneficiary's bank has the instruction. It can ask, but "I never received it" describes the present: an instruction still in the network can arrive after the answer. Refunding on that answer can pay both the payer and the beneficiary. [The domain model](../architecture/domain-model.md) left open when "not received" may count as a rejection.

## Decision

- Every instruction carries an **expiry**. The receiving bank must reject an instruction that first arrives at or after it.
- "Never received" reverses a payment only if the enquiry was **sent after the expiry plus a clock skew margin**, and the bank **never acknowledged or reported on** the instruction.
- Contradictory statements from a bank are never resolved automatically.
- A timeout, error or silence never ends a payment, however long it lasts.

## Alternatives considered

- **Refund after a long enough timeout.** Simple, and wrong whenever the bank did credit the beneficiary.
- **Refund on the first "never received".** Loses money when an instruction arrives late. `FailureScenariosTest` reproduces this case.
- **Ask the bank to cancel the instruction**, so it refuses it if it arrives later. Needs no synchronised clocks, but adds a message type with its own unknown outcomes. The better choice if clock trust became a problem.
- **Resend until acknowledged.** Safe, because the bank deduplicates by message id, and it completes more payments. Added with the outbox in Phase 6, alongside this rule: it still needs an expiry to know when to stop, and evidence once it has.

## Consequences

- A lost instruction ties up the payer's money for about 25 seconds with the default settings.
- Settle depends on participants honouring expiry and keeping reasonable time. Real instant payment schemes also put time limits on transactions, but these rules are Settle's own.
- A payment can stay `UNKNOWN` for as long as its bank is silent. That is deliberate, and operators can see it.
