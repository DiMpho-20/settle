# Operator console

Two pages. `http://localhost:8080` opens the desk, and the failure lab is linked from it. Why they are built this way is in [ADR-0010](../adr/0010-operator-console-as-static-pages.md).

## Operator desk

Lists what needs a person, what is on its way, and what finished lately. Choosing a payment shows everything recorded about it.

| Shown as | When | The operator can |
|---|---|---|
| Conflict | A bank contradicted a final outcome, and nobody has reviewed it | Record a review. It moves no money |
| Unknown, "You can decide" | The instruction can no longer arrive | Mark it as paid, or refund it |
| Unknown, "Next check" | The instruction could still arrive | Wait; the desk says from when a decision is allowed |
| "You can retry" | Delivery was given up, and the instruction has not expired | Send it again under the same id |

Below them, "Bank statements Settle cannot use" lists refused statements with the reason and how many later cycles wait. There is nothing to press: the bank has to send a correct one ([settlement](settlement.md#refused-statements)).

Every action needs a name and a reason. The rules are Settle's, described in [outbox.md](outbox.md#what-operators-can-do); the page only shows them.

## Failure lab

Each run is real. The page opens an account with R250.00, makes SIMA fail in the chosen way, pays account B-200 and draws what Settle records until the payment ends. Then it returns SIMA to normal.

| Failure | What SIMA does | How it ends |
|---|---|---|
| Lose the answer | Pays, but Settle never hears | Paid once |
| Stop halfway | Pays, sends the status and half of its answer, then goes silent | Paid once |
| Lose the instruction | Never receives the payment | Refunded once, after the instruction expired |
| Deliver it late | Receives it after it expired | Refunded once |
| Crash the bank | Stops right after paying | Paid once, when SIMA is back |
| Answer twice | Sends the same report two times | Paid once |
| Contradict itself | Says paid, then says rejected | Paid once, with a conflict on the desk |

"Stop halfway" shows why the time limit covers the whole answer. SIMA holds the connection for 30 seconds, and the payment ends long before that, because Settle hangs up after `settle.switch.request-timeout` and asks what happened. `FailureScenariosTest` shows that payments to another bank clear meanwhile, and `StalledBankTest` that settlement cycles do.

The verdict is not scripted. It compares three independent things:

- how much SIMA's own books say it paid;
- how much the payer has left;
- the invariant checker, run on the whole database.

If they do not agree on "paid once" or "refunded once", the page says something is wrong.

## Endpoints added for it

| Endpoint | Purpose |
|---|---|
| `GET /ops/desk` | Open items with what may be done about each, money in transit, and the last 20 finished payments |
| `GET /ops/payments/{id}/history` | States, deliveries, enquiries, reports and operator actions, in order |
| `GET /ops/invariants` | Runs the invariant checker now |
| `PUT /sim/banks/{code}/scenario` | Makes a simulated bank fail in a named way; `NORMAL` stops it |
| `GET /sim/banks/{code}/accounts/{account}` | What the bank's own books say |

## Limits

- **No login**, like the rest of `/ops`.
- A lab run changes how SIMA treats **every** payment until it ends, so two people should not run it at once. Another payment to B-200 during a run can produce a false alarm.
- `GET /ops/invariants` reads every table. That is fine for a simulator's data and would not be for a large database.
- A status report delivered twice is stored once, so the history cannot show the second copy.
