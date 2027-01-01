# Operator console

Four pages: the operator desk, incoming payments, settlement and the failure lab. `http://localhost:8080/console/desk.html` opens the desk. Why they are built this way is in [ADR-0010](../adr/0010-operator-console-as-static-pages.md).

## Homepage

`http://localhost:8080` opens the homepage, one of three pages that need no login, with the login page and the [sign-up page](customer-accounts.md). It explains what Settle does and leads to both.

![The homepage while SIMA is down: its payments wait around it, and the page counts them](images/homepage.jpg)

Visitors can stop and revive either bank or Settle, by button or by clicking the picture, and send one payment five times. All of it happens in their browser. Nothing reaches the simulated banks, and the page says that it is an illustration. To break a real (simulated) bank, use the [failure lab](#failure-lab).

![The section that explains a payment in four steps and links to each page](images/homepage-how-it-works.png)

The files are in `static/home`. A new file there is not public until `WebSecurity` names it ([ADR-0019](../adr/0019-public-homepage.md)).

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

## Incoming

Payments that other banks sent to Settle's customers, newest first: credited, turned away or settled. Choosing one shows what happened to it, what the bank wrote and the ledger entry that credited it. The search finds a payment by the bank's message id or reference, which is what a bank names when it asks.

With the simulation on, "Let a bank send one" makes a simulated bank send real messages that go wrong in one of six ways, and compares its answer with the customer's balance ([the six](incoming-payments.md#trying-it)). There is nothing to decide here: Settle decides each payment when it arrives.

## Settlement

![The settlement page: a list of cycles, and for the chosen one both records of a difference](images/console-settlement.png)

Lists settlement cycles, newest first. Settlement and reconciliation share this page, because every difference belongs to one cycle.

| Shown as | When |
|---|---|
| Open | The cut-off has not passed. The amount is what has cleared so far |
| Waiting | Settled, but a bank that was paid has sent no statement yet |
| Refused | A bank's statement cannot be used. Settle keeps asking ([why](settlement.md#refused-statements)) |
| Difference | Something needs a person |
| Explained | There were differences, and each has been closed |
| Matched | Everything agrees |

Choosing a cycle shows what went each way between Settle and each bank and what was paid in the end, what each bank's statement came to, every difference with Settle's record and the bank's side by side, and the ledger entry that paid the banks. A link leads from a difference to its payment.

A person closes a difference with a name and a reason. That moves no money ([why](settlement.md#exceptions-never-correct-the-ledger)). An older cycle stays on the list as long as something in it needs a person.

If Settle stops answering, the page keeps the last data and says how old it is. "Paid" means an entry in Settle's own ledger. No real bank is involved.

## Failure lab

Each run is real and is one payment of its own. Settle opens an account with R250.00, tells the chosen bank to treat this one payment badly, and pays account B-200. The page draws what Settle records until the payment ends. Other payments to the bank are not affected, so several people can use the lab at once ([ADR-0021](../adr/0021-a-lab-run-breaks-one-payment.md)). The examples below use SIMA. SIMB takes five seconds longer to decide.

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

The bank may accept the instruction of a run for at most 20 seconds, also where ordinary payments have more time. So "Lose the instruction" and "Deliver it late" end after about half a minute in every installation.

"Crash the bank" is offered only to an operator, and only if the bank keeps its books in a journal (`SIM_JOURNAL`). A bank that keeps them in memory forgets in the crash that it paid, and would then say that the payment never came. The page names the reason when a failure is not available.

If a run has no outcome in the longest time it can take, because the bank stays away, the page says "Not decided yet". Settle then keeps the money in transit and goes on asking, and the desk shows how it ends.

The verdict is not scripted. It compares three independent things:

- how much SIMA's own books say it paid;
- how much the payer has left;
- the invariant checker, run on the whole database.

If they do not agree on "paid once" or "refunded once", the page says something is wrong.

## Guests

If the deployment allows it, the sign-in page offers "Look around as a guest". A guest sees the desk, incoming payments and the settlement page without names, account numbers and reasons, and where an operator could act it says "Waits for an operator". It can run the failure lab, except for the crash, which would stop the bank for everybody. Settle itself refuses everything that is not on a list ([ADR-0016](../adr/0016-guest-access.md)).

## Endpoints added for it

| Endpoint | Purpose |
|---|---|
| `GET /ops/desk` | Open items with what may be done about each, money in transit, and the last 20 finished payments |
| `GET /ops/payments/{id}/history` | States, deliveries, enquiries, reports and operator actions, in order, with the ledger entries and the settlement cycle |
| `GET /ops/ledger-entries/{id}` | One ledger entry with its accounts |
| `GET /ops/incoming-payments`, `GET /ops/incoming-payments/{id}` | Payments from other banks, and the history of one |
| `GET /ops/invariants` | Runs the invariant checker now |
| `PUT /sim/banks/{code}/scenario` | Makes a simulated bank fail in a named way; `NORMAL` stops it |
| `GET /sim/lab?bank=…` | What can be run with a bank, and how long it takes here |
| `POST /sim/lab/runs`, `GET /sim/lab/runs/{paymentId}/books` | Starts a run, and compares both sides' books after it |
| `GET /sim/banks` | The banks to choose from |
| `POST /sim/banks/{code}/payments`, `GET /sim/banks/{code}/payments/{messageId}` | Makes a bank send a payment, and asks what it knows about it |
| `GET /sim/banks/{code}/accounts/{account}` | What the bank's own books say |

## Limits

- **No login by default**, like the rest of `/ops`. The [deployment](../deployment.md) switches one on.
- The settlement page loads at most 50 cycles and 100 open differences.
- "Crash the bank" stops the bank for everyone until it is back.
- `GET /ops/invariants` reads every table. That is fine for a simulator's data and would not be for a large database.
- A status report delivered twice is stored once, so the history cannot show the second copy.
