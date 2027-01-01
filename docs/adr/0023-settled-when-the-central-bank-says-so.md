# ADR-0023: A cycle is settled when the central bank says so

- **Status:** Accepted
- **Date:** 2027-01-01
- **Implementation:** V35, the `centralbank` package and `Settlement`, covered by `CentralBankTest`, `SettlementTest` and `ConsoleBrowserTest`

## Context

At the cut-off Settle posted its settlement entry and marked the cycle as settled, as if the money between banks moved by itself. In reality another institution moves it, and every question of this project comes back: the request can be lost, the answer can be lost, and the central bank can refuse.

## Decision

**Settling a cycle has three steps, and the second one is outside the database transaction.**

1. **Close.** In one transaction, under the cycle's lock, Settle checks the cut-off, marks the cycle as closed and stores the request (`settlement_instruction`). From here on no payment can join the cycle, so its amounts are fixed.
2. **Ask.** Settle sends the net positions to the central bank under the reference `settlement:<cycle>`. No lock and no connection is held while it waits.
3. **Settle.** After the confirmation, one transaction posts the entry, moves the payments to `SETTLED` and marks the cycle. Settle adds up the positions again and compares them with what was confirmed.

**Without a confirmation nothing is settled.** The cycle stays closed and open items stay owed. Settle asks again with the same reference after 5 seconds, then after twice as long each time, at most every minute. The central bank carries out each reference once and repeats its answer. So a lost answer, a crash between the steps and two instances that ask at the same time all move the money once.

**The central bank is simulated inside Settle's process, behind an interface.** It has tables of its own, writes them in its own transactions, and knows nothing of Settle's payments; an architecture test keeps it that way. Settle reads its tables in one place only, the invariant check S4, which compares both sides.

**An operator can make it fail.** The next requests can be refused, carried out with a lost answer, or not answered.

## Alternatives considered

- **Ask inside the settling transaction.** One step less, but the lock on the cycle would be held while another system thinks, and a rollback after the confirmation would leave money moved that Settle does not know of.
- **A separate process for the central bank.** More realistic, and it needs a third service in every deployment. What matters for correctness is the boundary, that is, separate transactions and an answer that can be lost. `FaultPoints` stops Settle exactly between the two books.
- **Send the request through the outbox.** The outbox belongs to payments, with their expiry and their enquiries. A cycle has one request and no expiry: it is asked until there is an answer.
- **Undo the cycle after a refusal.** The payments are final for the customers. What is left is a debt between banks, and it stays until it is paid.

## Consequences

- A cycle whose cut-off has passed can be unsettled for some time. The settlement page shows why and when Settle asks again, and the metric `settle_settlement_unconfirmed_cycles` counts them.
- A refusal resolves itself only when the central bank changes its mind. Real systems have a procedure for a bank without funds, which Settle has not.
- Cycles settled before V35 have no request, and S4 leaves them alone.
- The simulated central bank shares the database, so it also shares its backups. After a restore it has forgotten as much as Settle has.
