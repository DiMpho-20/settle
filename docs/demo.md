# Demo

A walkthrough of about five minutes that shows what Settle does and what proves it. All money is synthetic.

## Before you start

This walkthrough uses a copy on your own computer, because it changes how the banks behave. Steps 1 to 3 also work on the [live app](https://dm20-settle.onrender.com/console/login.html) as a guest.

Settlement normally happens once a day at 17:00. For the demo, a cycle closes every 20 seconds. The first command deletes the books of an earlier run:

```bash
docker compose down -v
SETTLE_CYCLE_LENGTH=20s docker compose up --build
```

Wait for `Started SettleApplication` in the log.

## Walkthrough

| | Do | Say |
|---|---|---|
| 1 | Open the [failure lab](http://localhost:8080/console/lab.html). Run **Stop halfway** | The bank pays, sends half of its answer and goes silent. A simpler system refunds now and pays twice, or waits forever |
| 2 | Point at the yellow note, then at the result on the right | Settle does not know, says so, and asks. The result compares both banks' books. It is not scripted |
| 3 | Open the [operator desk](http://localhost:8080/console/desk.html) and choose the payment | Every message and state, and below it each debit and credit. Nothing is left in transit |
| 4 | Open [Incoming](http://localhost:8080/console/incoming.html) and choose **Lose the answers** | The other direction. The bank hears nothing three times and sends the same message again. The customer is credited once, and both sides agree |
| 5 | Run the command below, then open [Settlement](http://localhost:8080/console/settlement.html) | One entry settles the difference between what went each way. The bank's statement is compared line by line |
| 6 | Choose the cycle marked **Difference** | Both records side by side. Reconciliation reports the difference and does not correct the ledger, because it cannot know who is right |
| 7 | Enter a name and a reason, and close it | The decision is stored with the person's name. No money moved |
| 8 | On the same page choose **Refuse** under "Make the central bank fail", run `./scripts/demo.sh` and wait for the cut-off | The central bank turns the request down. The cycle stays closed, the banks stay owed, and Settle asks again until it is confirmed |
| 9 | Open `FailureScenariosTest` or the [chaos results](design/chaos-testing.md#results) | The same failures run on every push, and at random while both programs are killed |

For step 5, this makes the bank's next statements wrong by one cent, makes a payment, and puts the bank right again after its cycle was compared:

```bash
./scripts/demo-difference.sh
```

## The scripts

| Script | Shows | Needs |
|---|---|---|
| `scripts/demo.sh` | Payments, a repeated request, a reused key, an overdraft, a refund | Any running stack |
| `scripts/demo-failures.sh` | A lost answer, a lost instruction, a crash | Any running stack |
| `scripts/demo-incoming.sh` | A bank pays a customer: once, in copies, twice, too late, and while Settle is stopped | The Compose stack |
| `scripts/demo-instances.sh` | One of two instances is killed while payments are made | [Two instances](operations/several-instances.md) |
| `scripts/demo-settlement.sh` | Settlement, a difference, and closing it through the API | Cycles of 20 seconds |
| `scripts/demo-difference.sh` | Leaves one difference open for the console | Cycles of 20 seconds |

With the login on, the scripts need to know [who you are](setup.md#quickstart).

## Recording it

The recording was made from an earlier version, before incoming payments were built. It shows steps 1 to 3 and 5 to 7, without sound, with a caption for each step. It is made from the running application and shows nothing that was not computed at that moment. Waiting time may be cut, and a cut is stated in the caption. A recording is made only from a commit whose tests have passed.

## Questions that come up

| Question | Short answer | More |
|---|---|---|
| Why not Kafka? | A second system could not commit together with the ledger | [ADR-0006](adr/0006-postgres-outbox-no-broker.md) |
| Why not microservices? | Local transactions would become distributed ones without a gain | [ADR-0002](adr/0002-modular-monolith-with-separate-simulators.md) |
| Why no ORM? | When a row is locked is the subject, so the SQL has to be visible | [ADR-0007](adr/0007-explicit-sql-over-orm.md) |
| What is the limit? | One account row that every payment to another bank passes through | [Load testing](design/load-testing.md) |
| Is it exactly once? | No message is. The effect is, because every receiver recognises a repeat | [ADR-0018](adr/0018-incoming-payments-decided-at-once.md) |
| What is missing? | Roles for operators, a way to return a payment, and what is in the list of gaps | [Known gaps](testing/known-gaps.md) |
