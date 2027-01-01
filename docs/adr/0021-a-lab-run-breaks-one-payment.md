# ADR-0021: A lab run breaks one payment, not a bank

- **Status:** Accepted
- **Date:** 2027-01-01
- **Implementation:** V32 and the `simulation` package, covered by `FailureLabTest` and `ConsoleBrowserTest`

## Context

The failure lab used to switch a whole bank to a failure, pay, and switch it back. That had three weaknesses:

- **It depended on settings that differ between installations.** Online, an instruction lives for three minutes so that a sleeping bank can wake up. The page waited for 150 seconds and then reported a failure, although Settle was right to wait.
- **It did not know the bank.** A bank without a journal forgets its books in a crash. It then says that it never received a payment it had credited, and Settle refunds. The lab promised "paid once".
- **Everyone shared it.** A run changed how the bank treated every payment, so visitors could not be allowed to use it.

## Decision

**A run is one ordinary payment, and only its own instruction meets the failure.**

- **Settle starts the run** (`POST /sim/lab/runs`): it opens an account, deposits money, and submits the payment with the reference `Failure lab` and a random part. The simulated bank is told to fail for that reference. Every other payment is treated as usual.
- **The payment carries its own instruction lifetime** (at most 20 seconds), stored in `payment.instruction_lifetime_ms`. The rule for refunds is unchanged: "never received" counts only after that instruction has expired. Only the lab sets the value, the payments API does not accept it, and the database refuses to change it later.
- **Settle says what can be run** (`GET /sim/lab`). It asks the bank whether it keeps its books. Without a journal, the crash is not offered, and the page says why. It also says how long each run takes with the settings of this installation.
- **The page does not guess.** If a run has no outcome after the longest expected time, the page says "Not decided yet", that Settle keeps the money in transit and goes on asking, and links to the payment.
- **Guests may run it**, except for the crash, which stops the bank for everyone. This changes [ADR-0016](0016-guest-access.md).

A bank without a journal that has restarted cannot give a statement for the time before either. It answers `410`, and Settle records the statement as lost, instead of reporting payments as missing.

## Alternatives considered

- **Wait longer in the page.** Three minutes of waiting for a demonstration, and still wrong with the next setting.
- **Shorten the lifetime for all payments online.** Then ordinary payments fail while the bank is waking up, which is why it is three minutes.
- **Make the crash work without a journal**, by keeping the bank in memory and only pretending to stop it. It would show something that does not happen. The limit is real, so the page explains it.
- **A separate bank for each visitor.** Isolation is complete, but it needs a process for each visitor.

## Consequences

- Several people can run different failures at the same time.
- A crash still affects everyone who uses the bank, as it must.
- The bank holds up to 1,000 failures for references, for 15 minutes each.
- The endpoint that switches a whole bank (`PUT /sim/banks/{code}/scenario`) remains for operators and scripts.
