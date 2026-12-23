# ADR-0011: Payments join their settlement cycle when they clear

- **Status:** Accepted
- **Date:** 2026-12-23

## Context

A cut-off divides cleared payments into cycles. The obvious way to settle is to wait until the cut-off has passed and then collect every payment with a clearing time before it.

That loses payments. A payment can read the time at 16:59:59.999 and commit at 17:00:00.050. If settlement runs in between, it cannot see the payment, and the next cycle does not collect it either, because its clearing time is before the cut-off. A grace period makes this rare but not impossible.

## Decision

- The transaction that clears a payment also **stores its clearing time and its cycle**. It holds a shared lock on the cycle's row until it commits.
- Settling takes an **exclusive lock** on that row first. It therefore waits for payments that are still clearing into the cycle, and a payment that comes later finds the cycle settled, reads the time again and joins the next one.
- Cycles are kept **per currency** and follow each other **without gaps**: each opens when the last one closed, even if Settle was down for days.
- A cycle settles in **one transaction**: positions, one ledger entry, the payments' move to `SETTLED`, and the cycle's own status.
- `payments` owns the interface it needs for this (`ClearingCycles`) and `settlement` implements it, so payments still do not depend on settlement.

The database backs this up: one settlement entry per cycle, no payment into a settled cycle or outside a cycle's times, no change to a settled cycle.

## Alternatives considered

- **Collect by clearing time after a grace period.** No lock and no extra columns, but a slow transaction can still be missed, and nothing would show it.
- **Collect every cleared payment that has no cycle yet.** Loses nothing, but a payment's cycle would then depend on when the job happened to run, not on the cut-off (S3).
- **`SERIALIZABLE` for clearing and settling.** PostgreSQL would detect the conflict, at the price of retries on every clearing. The shared lock costs nothing until the cut-off.
- **Settle each payment on its own (gross settlement).** Simpler and without cycles, but it needs one transfer between banks per payment. Netting is what the project sets out to show.

## Consequences

- Payments clearing at the same time do not wait for each other because of this: shared locks do not conflict.
- A clearing transaction that hangs delays the settlement of its cycle. It cannot be left out of it.
- Every payment has its cycle from the moment it clears, so "which day does this belong to?" always has an answer.
- If the clock moves back across a cut-off that was already settled, clearing fails until the time has passed again. The bank's report is not lost: it is sent again, or Settle asks.
