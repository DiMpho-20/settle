# Invariants specification

This is Settle's correctness contract. Each invariant has an identifier, a precise statement, where it is enforced and how it is verified. Every invariant has tests that notice when it is broken ([mapping](../testing/strategy.md#invariant-to-test-mapping)). For the two rules about concurrent transfers, L4 and L6, a deliberately naive implementation runs through the same tests and fails them.

Status: all implemented.

## Safety invariants (must hold at every committed state)

| ID | Invariant | Enforced by | Verified by |
|---|---|---|---|
| **L1 Balanced entries** | For every journal entry, the postings sum to zero, and there are at least two postings | Deferred constraint trigger at commit; ledger API | SQL check; unit and property tests |
| **L2 Single currency per entry** | All postings in an entry use accounts of the same currency | Constraint trigger; ledger API | SQL check; unit tests |
| **L3 Append only** | Journal entries and postings are never updated or deleted, and a committed entry never gains a posting | Database role without `UPDATE`/`DELETE` grants; blocking triggers, also for postings outside the transaction that created their entry | Tests that attempt each and expect failure |
| **L4 Derivable balances** | Every cached balance equals the sum of that account's postings | Trigger that adds each posting to its account's balance; no other change of a balance is accepted | Invariant checker: rebuild and compare |
| **L5 Conservation** | For each currency, the sum of all account balances is zero (follows from L1, checked independently) | L1 | Invariant checker |
| **L6 Overdraft floor** | No account's balance passes its floor at any commit | Locked check-then-post inside the transaction; `CHECK` on cached balance | Concurrent transfer tests |
| **P1 Exactly-once effect** | A payment has at most one entry of each type; clearing and reversal never both exist | Unique indexes, one on payment and entry type and one across clearing and reversal; state machine | SQL check; duplicate and chaos tests |
| **P2 Idempotent requests** | One idempotency key maps to at most one payment. Same key and same fingerprint returns the original response; same key and different fingerprint is rejected | Unique key; stored fingerprint and response | API idempotency tests, including concurrent duplicates |
| **P3 Legal transitions** | Every payment transition is in the allowed set; terminal states never change | State machine; conditional `UPDATE … WHERE state = :expected`; triggers on `payment`, which also refuse any change to what a payment is for and a payment that starts in another state than `RECEIVED` | Invariant checker over the transition log; state-machine unit tests; property tests with random event orders |
| **P4 Ledger matches lifecycle** | The ledger effects of a payment match its state (e.g. `ACCEPTED`/`ROUTED`/`UNKNOWN` ⇒ funds in transit; `REVERSED` ⇒ net effect on the customer is zero), and each entry moves the payment's amount between the right accounts | Ledger writes and transitions in one transaction | Invariant checker (entries for each state, their amounts and accounts, and money in transit equal to the payments in flight) |
| **P5 No outcome without evidence** | A payment is `CLEARED` only on an acceptance from the beneficiary's bank. It is `REVERSED` only on that bank's rejection, or on its statement, given after the instruction expired, that it never received it. Silence is never evidence. The only other way is an operator's recorded decision, possible once the instruction can no longer arrive | Resolver and repair conditions ([ADR-0009](../adr/0009-refund-only-on-evidence.md)); evidence stored with each payment | Invariant checker; failure scenario tests |
| **M1 Atomic intent** | Any state change that requires an outgoing message commits an outbox event in the same transaction | Same transaction; deferred constraint trigger refuses an accepted off-us payment without an event | Invariant checker; crash-injection tests |
| **M2 Inbound deduplication** | Processing the same inbound message id twice has no additional effect | Message id, unique for each bank, recorded in the transaction that applies it | Invariant checker (at most one final report applied per payment); duplicate-delivery and crash-injection tests |
| **I1 One credit for each incoming payment** | A bank's message id is decided once, and its reference is credited at most once, however often and wherever it arrives | Lock on the message id; unique indexes on bank and message id, bank and credited reference, and the ledger entry | Invariant checker; `ReceiveInstructionTest`, `TwoInstancesTest`, chaos runs |
| **I2 Incoming payment matches the ledger** | A credited incoming payment has exactly one entry, which moves its amount from "due from" that bank to the customer it names. A rejected one has none | One transaction; `CHECK` that each outcome has what belongs to it | Invariant checker |
| **I3 A decision is final** | A decided incoming payment only ever becomes settled, and its history says how it got there | Trigger on `incoming_payment`; append-only history | `IncomingPaymentRowProtectionTest`; invariant checker |
| **I4 A return goes back, once** | An incoming payment has at most one return that did not fail, and it pays the whole amount to the account the money came from | Lock on the incoming payment; trigger on `incoming_payment_return` | Invariant checker; `ReturnIncomingTest` |
| **S1 Settlement nets to zero** | For a cycle, the net positions across all participants and the home institution sum to zero. A bank's position is what Settle owes it less what it owes Settle | Computation in the settling transaction | Invariant checker (sum is zero, and each position equals its payments of both directions); settlement tests |
| **S2 Settle once** | Each cycle has at most one settlement entry; rerunning settlement produces no new postings | Unique index on the entry's reference; settled cycles cannot change; exclusive lock on the cycle | Rerun, concurrency and crash tests; invariant checker (the entry moves each net position through the settlement account, and what the ledger owes a bank, and is owed by it, equals the unsettled payments) |
| **S4 Settled means confirmed** | A cycle with money to move is settled only after the central bank confirmed it, and what Settle settled for each bank is what the central bank moved | The request's state is checked in the settling transaction; trigger on `settlement_cycle` ([ADR-0023](../adr/0023-settled-when-the-central-bank-says-so.md)) | Invariant checker, which reads both books; `CentralBankTest` |
| **S3 Cut-off membership** | Each cleared or credited payment belongs to exactly one settlement cycle, determined by the time of that and the cut-off | Assigned when it clears, under a lock settlement waits for ([ADR-0011](../adr/0011-payments-join-their-settlement-cycle-when-they-clear.md)); triggers refuse a settled cycle or a time outside it | Boundary tests at cut-off; invariant checker (membership, settled together, no gaps between cycles) |

## Liveness invariants (must hold eventually, once faults stop)

| ID | Invariant | Verified by |
|---|---|---|
| **V1 No stuck payments** | Every non-terminal payment reaches a terminal state within a bounded time after faults stop | Chaos runs end with a quiescence phase, then check no non-terminal payments older than the bound |
| **V2 No lost messages** | Every outbox event is eventually delivered or dead-lettered; dead letters are visible to operators | Retry and dead-letter tests; chaos runs, in the same way as V1 |
| **V3 Full reconciliation** | After a cycle is reconciled, every Settle record and every statement line, in both directions, is matched or raised as an exception | Reconciliation tests with injected mismatches; invariant checker; chaos runs, which also check that every cycle settles and every statement arrives |

## Observability requirement

**O1 Traceability**: for any payment id, its transitions, attempts, inbound messages, outbox events and journal entries can be retrieved, and every log line about it carries its correlation id. How: [Observability](../design/observability.md).

## The invariant checker

The checker is a set of read-only SQL queries, one per invariant where possible, each returning the violating rows. It runs:

- after every integration and property test,
- at the end of every chaos run,
- on demand against a running system, with `--check-invariants` ([how](../design/chaos-testing.md#checking-a-running-system)).

A run passes only if every query returns zero rows.
