# Operator console

Eight pages: the overview, the operator desk, payments, accounts, incoming payments, settlement, the banks and the failure lab. On a phone the menu is a bar above the page, and choosing a row opens it in place of the list. `http://localhost:8080/console/overview.html` opens the overview, which is also where a login leads. Why they are built this way is in [ADR-0010](../adr/0010-operator-console-as-static-pages.md).

## Homepage

`http://localhost:8080` opens the homepage, one of three pages that need no login, with the login page and the [sign-up page](customer-accounts.md). It explains what Settle does and leads to both.

![The homepage while SIMA is down: its payments wait around it, and the page counts them](images/homepage.jpg)

Visitors can stop and revive either bank or Settle, by button or by clicking the picture, and send one payment five times. All of it happens in their browser. Nothing reaches the simulated banks, and the page says that it is an illustration. To break a real (simulated) bank, use the [failure lab](#failure-lab).

![The section that explains a payment in four steps and links to each page](images/homepage-how-it-works.png)

The files are in `static/home`. A new file there is not public until `WebSecurity` names it ([ADR-0019](../adr/0019-public-homepage.md)).

## Overview

![The overview: what is on the way, the last 24 hours, the next settlement, what needs a person, and the banks](images/console-overview.png)

Answers three questions at a glance: does something need a person, does every bank answer, and what happened lately. The heading is the answer to the first. Every number comes from the database when the page asks, and everything listed leads to its own page. The numbers of waiting work are the ones that the [metrics](observability.md) report.

## Operator desk

Lists what needs a person, what is on its way, and what finished lately. Choosing a payment, or entering its id, shows everything recorded about it:

- **What happened:** its states, each message to and from the bank, and what operators did.
- **Where the money went:** its ledger entries, with every debit and credit, and what is still in transit.
- A link to its settlement cycle, once it has cleared.

The address contains the payment's id, so a link to one payment can be passed on.

| Shown as | When | The operator can |
|---|---|---|
| Conflict | A bank contradicted a final outcome, used the id of an earlier report for a different one, or named two payments in one report, and nobody has reviewed it | Record a review. It moves no money |
| Unknown, "You can decide" | The instruction can no longer arrive | Mark it as paid, or refund it |
| Unknown, "Next check" | The instruction could still arrive | Wait; the desk says from when a decision is allowed |
| "You can retry" | Delivery was given up, and the instruction has not expired | Send it again under the same id |
| "You can retry", "It was never sent" | Settle gave up before it could write an instruction, so no bank has heard of the payment | Send it, or refund it at once |

Below them, "Bank statements Settle cannot use" lists refused statements with the reason and how many later cycles wait. There is nothing to press: the bank has to send a correct one ([settlement](settlement.md#refused-statements)).

Every action needs a name and a reason. With a login, the name is the one that signed in and cannot be changed. The rules are Settle's, described in [outbox.md](outbox.md#what-operators-can-do); the page only shows them.

## Payments

![The list of payments with its filters, and one payment with its history](images/console-payments.png)

All payments, page by page, by state, bank, time, account or reference. The filters are in the address, so a view can be passed on. Choosing a payment shows the same history as on the desk.

"Make a payment" opens a form: choose the payer and the payee, or a bank and an account there, enter the amount and confirm. The form then shows what happens until the outcome is final. Each form has one idempotency key until its payment has an answer, so pressing twice, or again after a lost answer, pays once.

## Accounts

Finds customers' accounts by name or number. An account shows its balance and a statement: every movement with the balance after it, what it was, the other side and a link to the payment. New accounts and synthetic money are made here too.

## Incoming

Payments that other banks sent to Settle's customers, newest first: credited, turned away or settled. Choosing one shows what happened to it, what the bank wrote and the ledger entry that credited it. The search finds a payment by the bank's message id or reference, which is what a bank names when it asks.

With the simulation on, "Let a bank send one" makes a simulated bank send real messages that go wrong in one of six ways, and compares its answer with the customer's balance ([the six](incoming-payments.md#trying-it)). Settle decides each payment when it arrives. What an operator can do is [send one back](incoming-payments.md#sending-one-back).

## Settlement

![The settlement page: a list of cycles, and for the chosen one both records of a difference](images/console-settlement.png)

Lists settlement cycles, newest first. Settlement and reconciliation share this page, because every difference belongs to one cycle.

| Shown as | When |
|---|---|
| Open | The cut-off has not passed. The amount is what has cleared so far |
| Waiting | Closed, but the central bank has not answered yet. Or settled, but a bank that was paid has sent no statement yet |
| Refused | The central bank refused to move the money. Or a bank's statement cannot be used. Settle keeps asking ([why](settlement.md#refused-statements)) |
| Difference | Something needs a person |
| Explained | There were differences, and each has been closed |
| Matched | Everything agrees |

Choosing a cycle shows what went each way between Settle and each bank and what was paid in the end, what each bank's statement came to, every difference with Settle's record and the bank's side by side, and the ledger entry that paid the banks. A link leads from a difference to its payment.

A person closes a difference with a name and a reason. That moves no money ([why](settlement.md#exceptions-never-correct-the-ledger)). An older cycle stays on the list as long as something in it needs a person.

If Settle stops answering, the page keeps the last data and says how old it is. "Paid" means an entry in Settle's own ledger. No real bank is involved.

## Banks

![The page about the banks: one bank with its payments by state, and the latest messages](images/console-banks.png)

One entry for each bank: whether it answers now and how fast, how it usually decides, whether its books survive a crash, its payments in the last 24 hours by state, what will be paid at the next settlement, and the latest messages in both directions with a link to each payment.

An operator can make a bank fail for everybody's payments until they put it back, for example **It is out of order**. Payments then wait in transit, and nobody is refunded on a guess. The same page makes the simulated central bank lose, miss or refuse the next request.

A bank is asked at most once a second, however many people look.

## Failure lab

Each run is real and is one payment of its own. Settle opens an account with R250.00, tells the chosen bank to treat this one payment badly, and pays account B-200. The page draws what Settle records until the payment ends. Other payments to the bank are not affected, so several people can use the lab at once ([ADR-0021](../adr/0021-a-lab-run-breaks-one-payment.md)). The examples below use SIMA. SIMB takes five seconds longer to decide.

| Failure | What SIMA does | How it ends |
|---|---|---|
| Lose the answer | Pays, but Settle never hears | Paid once |
| Stop halfway | Pays, sends the status and half of its answer, then goes silent | Paid once |
| Lose the instruction | Never receives the payment | Refunded once, after the instruction expired |
| Deliver it late | Receives it after it expired | Refunded once |
| Put it out of order | Answers every attempt with an error for a few seconds | Paid once, at a later attempt with the same id |
| Crash the bank | Stops right after paying | Paid once, when SIMA is back |
| Answer twice | Sends the same report two times | Paid once |
| Contradict itself | Says paid, then says rejected | Paid once, with a conflict on the desk |

"Stop halfway" shows why the time limit covers the whole answer. SIMA holds the connection for 30 seconds, and the payment ends long before that, because Settle hangs up after `settle.switch.request-timeout` and asks what happened. `FailureScenariosTest` shows that payments to another bank clear meanwhile, and `StalledBankTest` that settlement cycles do.

The bank may accept the instruction of a run for at most 20 seconds, also where ordinary payments have more time. So "Lose the instruction" and "Deliver it late" end after about half a minute in every installation.

"Crash the bank" is offered only to an operator, and only if the bank keeps its books in a journal (`SIM_JOURNAL`). A bank that keeps them in memory forgets in the crash that it paid, and would then say that the payment never came. The page names the reason when a failure is not available.

If a run has no outcome in the longest time it can take, because the bank stays away, the page says "Not decided yet". Settle then keeps the money in transit and goes on asking, and the desk shows how it ends.

Each run shows six things: what is simulated, what is expected, what happened (the drawing), how Settle handled it, the ledger entries, and whether the invariants held.

The verdict is not scripted. It compares three independent things:

- how much SIMA's own books say it paid;
- how much the payer has left;
- the invariant checker, run on this payment.

What happened is then compared with what was expected. The two can differ and still be right: a bank that stays away too long makes a refund of what usually ends paid. If the three do not agree on "paid once" or "refunded once", the page says something is wrong.

## Guests

If the deployment allows it, the sign-in page offers "Look around as a guest". A guest sees the pages without names, account numbers and reasons, and where an operator could act it says "Waits for an operator". It can open demo accounts, pay from them and run the failure lab, except for the crash, which would stop the bank for everybody. Settle itself refuses everything else ([who may do what](../operations/access.md)).

## Endpoints added for it

| Endpoint | Purpose |
|---|---|
| `GET /ops/overview`, `GET /ops/banks`, `GET /ops/banks/{code}/messages` | The overview, and what goes on with each bank |
| `GET /ops/desk` | Open items with what may be done about each, money in transit, and the last 20 finished payments |
| `GET /ops/payments/{id}/history` | States, deliveries, enquiries, reports and operator actions, in order, with the ledger entries and the settlement cycle |
| `GET /ops/ledger-entries/{id}` | One ledger entry with its accounts |
| `GET /ops/incoming-payments`, `GET /ops/incoming-payments/{id}` | Payments from other banks, and the history of one |
| `GET /payments`, `GET /accounts`, `GET /accounts/{id}/statement` | Lists, page by page |
| `POST /ops/incoming-payments/{id}/return` | Sends an incoming payment back |
| `GET /sim/central-bank`, `PUT /sim/central-bank/behaviour` | How the central bank behaves |
| `GET /ops/invariants` | Runs the invariant checker now |
| `PUT /sim/banks/{code}/scenario` | Makes a simulated bank fail in a named way; `NORMAL` stops it |
| `GET /sim/lab?bank=…` | What can be run with a bank, and how long it takes here |
| `POST /sim/lab/runs`, `GET /sim/lab/runs/{paymentId}/books` | Starts a run, and compares both sides' books after it |
| `GET /sim/banks` | The banks to choose from |
| `POST /sim/banks/{code}/payments`, `GET /sim/banks/{code}/payments/{messageId}` | Makes a bank send a payment, and asks what it knows about it |
| `GET /sim/banks/{code}/accounts/{account}` | What the bank's own books say |

## Speed and layout

Measured with Lighthouse on its simulated phone, against a local copy, before and after Sprint 14. Layout shift should stay below 0.1.

| Page | Performance | Layout shift before | After |
|---|---|---|---|
| Desk | 78, now 100 | 0.58 | 0 |
| Incoming | 78, now 100 | 0.57 | 0 |
| Settlement | 99, now 100 | 0.07 | 0 |
| Failure lab | 88, now 100 | 0.24 | 0 |
| Payments, Accounts | new, 100 | | 0 |

Accessibility is at 100 on all of them. The pages used to draw their frame first and move it when data arrived. Now each page keeps the room for what it loads, and the font is requested with the page.

## Limits

- **No login by default**, like the rest of `/ops`. The [deployment](../deployment.md) switches one on.
- The settlement page loads at most 50 cycles and 100 open differences.
- "Crash the bank" stops the bank for everyone until it is back.
- `GET /ops/invariants` reads every table. With 60,000 payments it took a third of a second on the test machine. The failure lab checks only its own payment, which took 16 ms there and does not grow with the rest.
- A status report delivered twice is stored once, so the history cannot show the second copy.
