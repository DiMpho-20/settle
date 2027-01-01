# Settlement and reconciliation

How Settle and other banks pay each other for the payments they made for one another, and how it checks its own records against theirs. The locking decision behind it is [ADR-0011](../adr/0011-payments-join-their-settlement-cycle-when-they-clear.md).

## What settlement means here

When a payment clears, the beneficiary has their money, but it came from their own bank. Settle still owes that bank. Those debts add up in one account per bank (`DUE-TO-SIMA-ZAR`). An [incoming payment](incoming-payments.md) is the reverse: Settle's customer has the money, and the bank owes it (`DUE-FROM-SIMA-ZAR`). Once a day only the difference moves, through Settle's account at the central bank (`SETTLEMENT-ZAR`, simulated).

| | Debit | Credit |
|---|---|---|
| A payment to the bank clears | Payments in transit | Due to the bank |
| A payment from the bank is credited | Due from the bank | Customer |
| The cycle settles, one entry for all banks | Due to each bank | Due from each bank |
| | Settlement account, if the banks owe more | Settlement account, if Settle owes more |

For example, Settle sent SIMA R400 and received R250 from it. The entry clears both accounts and pays R150. A bank that sent more than it received pays Settle, and its net position is negative.

## Cycles

A cycle runs from one cut-off (included) to the next (not included). The default cut-off is 17:00 in Johannesburg, so a payment that clears at exactly 17:00:00 belongs to the next day.

```mermaid
stateDiagram-v2
    [*] --> Open: the first payment clears or is credited in it, or time reaches it
    Open --> Closed: after the cut-off
    Closed --> Closed: no confirmation, ask again
    Closed --> Settled: the central bank confirms
    Settled --> [*]
```

A payment gets its time and cycle in the transaction that clears it, or credits it if it comes from another bank. Settling has three steps ([ADR-0023](../adr/0023-settled-when-the-central-bank-says-so.md)):

1. **Close**, in one transaction. Settle locks the cycle, which waits for payments still clearing or being credited into it, closes it and stores the request. Nothing can join it any more.
2. **Ask the central bank** to move the net positions, outside any transaction.
3. **Settle**, in one transaction. Settle adds up both directions for each bank, compares them with what was confirmed, stores one position per bank and one for itself with the opposite sign (S1), posts one ledger entry (S2), moves the payments to `SETTLED` and marks the cycle.

A crash in the first or last step rolls it back whole, and a crash between them leaves a closed cycle, which the next run goes on with. Running it twice finds the cycle settled and changes nothing. A unique index on the entry's reference refuses a second one whatever the code does.

### When the central bank does not confirm

| The central bank | Settle |
|---|---|
| Refuses | Keeps the cycle closed and shows the reason. It asks again after 5 seconds, then after twice as long each time, at most every minute |
| Does not answer, or the answer is lost | The same. The reference stays `settlement:<cycle>`, and the central bank carries out each reference once, so asking again is safe |
| Confirmed, but Settle crashed before it noted that | Asks again and gets the same confirmation |

Meanwhile payments of the cycle stay `CLEARED`, and what the banks are owed stays in their accounts. The next cycle is not held up. Invariant S4 compares what Settle settled with what the central bank moved.

The central bank is simulated in Settle's own process, with tables and transactions of its own. An operator can make it fail on the settlement page or with [`PUT /sim/central-bank/behaviour`](../api/reference.md#put-simcentral-bankbehaviour).

Quiet days settle too, without an entry, so that a bank's statement for them is still checked. If Settle was down for some days, the next cycle covers all of them.

## Statements

After a cycle has settled, Settle asks every bank what it booked in that period: `GET /statements?currency=ZAR&from=...&to=...`. The answer is inspired by camt.053: a header with totals, and one entry per payment with the instruction it was for, the amount, the account at the receiving bank and the booking time. `creditDebitIndicator` says which way it went: `CRDT` for a payment from Settle, which the bank credited to its customer, and `DBIT` for one to Settle, which it took from its customer. The simulated bank writes it from its own books, which Settle never writes to.

A bank refuses (`409`) while the period is not over by its own clock, because more could still be booked. Settle refuses a statement for another bank, currency or period, one whose text contains control characters, one whose entries do not add up to its totals, or one that reuses the id of an earlier statement. Either way it asks again. All banks are asked at the same time. It asks for a bank's oldest missing statement first, except that one it refused does not hold up the next. The whole statement has to arrive within `settle.switch.request-timeout` (2 s) and may be at most `settle.switch.max-statement-size` (10 MB). A larger one is refused whole. Settle never reconciles part of a statement.

### Refused statements

A statement that arrived but cannot be used is stored in `refused_statement`, one row for each cycle and bank, with the reason, the first 1,000 characters of the answer, and how often it was refused. The operator desk and `GET /ops/refused-statements` show it as long as no usable one has arrived. The bank has to send a correct one, and Settle then takes it by itself.

Meanwhile later statements of that bank are fetched and compared. The refused one is asked for again after 10 seconds, then after twice as long each time, at most every 10 minutes. A later statement can list a payment of the missing one, or miss a payment that the refused one may contain. Such a difference is still raised, because nobody can know, and its reason names the refused statement. It closes by itself once the good statement explains it.

A bank that restarted and kept no journal answers `410` for a period that began before the restart, because it no longer knows all of it. Settle records the statement as `LOST`, does not ask again, and raises no differences for that cycle. The settlement page shows that the cycle could not be checked with this bank.

A bank that does not answer, or answers that the period is not over, has not sent anything to refuse. That is only logged, and later statements of that bank wait, because the bank may answer at any moment.

Settling and reconciling are separate background jobs, and neither waits for the outbox or for enquiries. A bank that does not answer, or stops halfway through an answer, delays its own reconciliation and not the settlement of any cycle ([ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md)).

## Matching

A line and a payment are tied by the **instruction's message id**, or, if the bank did not give one Settle knows, by the **payment reference** (end-to-end id). The two directions are kept apart, because their ids come from different banks. Then the amount and the account must be equal; there is no tolerance. Every line and every payment of the cycle ends up with one of these results (V3), and a reason in words:

| Result | Meaning |
|---|---|
| `MATCHED` | Same payment, amount and account |
| `MISSING_FROM_STATEMENT` | Settle cleared it, or credited it if it came from the bank, but the bank does not list it |
| `UNKNOWN_PAYMENT` | The bank booked something Settle never sent, or never received |
| `DUPLICATE_LINE` | The bank booked a payment again |
| `AMOUNT_MISMATCH`, `WRONG_ACCOUNT` | The bank booked something other than what was instructed |
| `REFUNDED_HERE` | The bank paid, but Settle gave the payer their money back |
| `REJECTED_HERE` | The bank took the money from its customer, but Settle turned the payment away |
| `NOT_CLEARED_HERE` | The bank paid, but Settle does not know the outcome yet |

Everything but `MATCHED` is an exception and goes to the queue. Storing the statement, its lines and the results is one transaction, at most once per bank and cycle.

### Differences that are only timing

A bank books a payment a moment before Settle hears of it. Around a cut-off the two can fall into different cycles, and if the report was lost, Settle may learn of it much later. So a line is compared with all payments to that bank, not only those of the cycle:

- The payment has already cleared, in the next cycle: matched at once, and the reason says so.
- The payment has not cleared yet: `NOT_CLEARED_HERE` is raised. When the payment's own cycle is reconciled, its earlier line is matched and the exception is closed automatically, with a link to that match.
- The payment is missing, and its line is on the next statement: closed in the same way. This is the usual case for incoming payments near a cut-off, because the bank books a payment only once it has Settle's answer.

### Exceptions never correct the ledger

Reconciliation finds that two records disagree. It cannot know which is right. If it "fixed" the ledger, a bank's mistake would become Settle's. A person looks, records who they are and what they found, and the exception closes. A correction of money is a new payment. An architecture test keeps the reconciliation code away from the ledger.

## Operator endpoints

The [settlement page](operator-console.md#settlement) of the console shows all of this.

| Endpoint | What it does |
|---|---|
| `GET /ops/settlement-cycles`, `GET /ops/settlement-cycles/{id}` | Cycles with net positions and what became of each bank's statement; newest first, at most 50. For an open cycle the positions are what has cleared so far |
| `GET /ops/reconciliation-exceptions` | Open exceptions, newest first, at most 100; `?includeResolved=true` for all, `?cycleId=` for one cycle |
| `GET /ops/refused-statements` | Statements Settle could not use and still waits for; `?includeResolved=true` for all |
| `POST /ops/reconciliation-exceptions/{id}/resolution` | Closes one, with `operator` and `reason`. `409` if it is already closed |

A bank that is missing from a cycle's `statements` has not delivered a usable one yet. If it sent one that was refused, `GET /ops/refused-statements` says why; otherwise the log does. `--check-invariants --stuck-after=...` reports it as well (V3).

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `settle.settlement.cut-off`, `.zone` | `17:00`, `Africa/Johannesburg` | When a day's cycle closes |
| `settle.settlement.cycle-length` | none | For demonstrations: close a cycle every so often instead (`SETTLE_CYCLE_LENGTH=20s`) |
| `settle.settlement.poll-interval` | `5s` | How soon after the cut-off a cycle closes |
| `settle.reconciliation.poll-interval` | `10s` | How often outstanding statements are asked for |

A new cut-off applies from the next cycle on; the open one keeps the time it was created with.

## Trying it

```bash
SETTLE_CYCLE_LENGTH=20s docker compose up --build
./scripts/demo-settlement.sh
```

Use a fresh database for this (`docker compose down -v`), because an open daily cycle keeps its cut-off. The simulated bank writes wrong statements on request: `PUT /admin/behaviour` with `statementFault` set to `OMIT_LINE`, `REPEAT_LINE`, `WRONG_AMOUNT`, `WRONG_ACCOUNT`, `INVENT_LINE` or `UNAVAILABLE`. Its books stay right.

To see a cycle wait, choose "Refuse" on the settlement page before a cut-off, or:

```bash
curl -X PUT http://localhost:8080/sim/central-bank/behaviour -H 'Content-Type: application/json' -d '{"scenario": "REFUSE", "requests": 3}'
```

## Limits

- **Netting is between Settle and each bank.** What two banks owe each other is not Settle's business.
- **A bank always pays.** What one owes is taken as received at the cut-off, and nothing limits how much it can owe until then.
- **The central bank does not look at funds.** It refuses only when told to, and there is no procedure for a bank that cannot pay.
- **Every day is a business day.** There are no weekends or holidays.
- **A statement is accepted once.** If a bank corrects one, a person closes the exceptions.
