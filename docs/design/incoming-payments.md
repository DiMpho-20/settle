# Incoming payments

How another bank pays a customer of Settle. The decisions and their alternatives are in [ADR-0018](../adr/0018-incoming-payments-decided-at-once.md), the endpoints in the [API reference](../api/reference.md#payments-from-other-banks).

![The page for incoming payments: buttons that make a bank send one, the latest payments, and the history of the chosen one](images/console-incoming.png)

## Lifecycle

Settle decides at once, so there is no state in between:

```mermaid
stateDiagram-v2
    [*] --> CREDITED: valid, on time and new
    [*] --> REJECTED: cannot be credited
    CREDITED --> SETTLED: its cycle settles
    REJECTED --> [*]
    SETTLED --> [*]
```

The sending bank does have an uncertain state, until it gets an answer:

```mermaid
stateDiagram-v2
    [*] --> SENT
    SENT --> SENT: no answer, send the same message again
    SENT --> CREDITED: Settle says so
    SENT --> REJECTED: Settle says so
    SENT --> NOT_RECEIVED: expired, and Settle never had it
```

## Success

```mermaid
sequenceDiagram
    autonumber
    participant B as Sending bank
    participant S as Settle
    B->>S: POST /participants/SIMA/instructions (expires at T)
    Note over S: One transaction: lock the message id, check,<br/>join the open cycle, credit the customer, store the answer
    S-->>B: ACSC, with a report id
    B->>B: Debits its customer
    Note over S: After the cut-off: one entry for the net amount
    S->>B: GET /statements
    B-->>S: Payments of both directions, compared line by line
```

| Event | Debit | Credit |
|---|---|---|
| Credited | Due from the bank | Customer |
| Settled, together with everything else of the cycle ([how](settlement.md)) | Settlement account | Due from the bank |

## Rejection

A rejection is an answer like any other. It is stored and stays the same however often the message comes. No money moves.

| Reason | When |
|---|---|
| `TM01` | It arrived at or after its expiry |
| `AC01` | There is no such customer account. Settle's own accounts count as unknown |
| `AM03` | The account has another currency |
| `AC04` | The account is closed |
| `AM05` | The bank's reference was credited before, in another message. The answer names it |
| `AM02` | The amount would take the balance past what the ledger can hold |

A message that is no instruction to Settle gets `400` and is not stored: missing or oversized fields, an amount that is not positive or has too many decimals, another bank named as sender or receiver, or control characters in a text. A `400` says that Settle has done nothing.

The same message id with other content gets `409`, whatever the first one's outcome was. The other content is added to the first payment's history, and the console shows it. Two copies count as the same if every field that matters is equal, also when a program wrote the JSON differently.

## Retry

The sender does not have to know what went wrong. It sends **the same message**, with the same id, until it gets an answer or the message expires.

| What happened | What the repeated message finds |
|---|---|
| The message was lost | Nothing. It is decided now |
| Settle stopped before the commit | Nothing, because the transaction rolled back. It is decided now |
| Settle stopped after the commit, or its answer was lost | The stored answer |
| Two copies arrive together, at one instance or at two | One waits for the other, then gets its answer |
| Settle is busy or without a database: `503` | Nothing. It should wait for `Retry-After` first |

## Recovery

Once the message has expired, sending it again cannot help. The bank waits for the margin between clocks (5 s) and asks: `GET /participants/{code}/instructions/{messageId}`.

| Answer | Meaning |
|---|---|
| `200` with the report | Credited or rejected, as decided at the time |
| `404` that names the message | Never received, and it never will be credited. The bank's customer keeps the money |
| Anything else | No answer. Ask again |

**Why the `404` is final.** Settle credits nothing that arrives at or after its expiry. A copy might be in the middle of being decided when the question comes. Both take the same lock on the message id, so the question waits and then sees the result. The bank asked after the expiry, so any later copy is late.

The simulated bank follows these rules. With a journal it also survives its own crash: it reads which payments have no answer and goes on with the same messages. If its books and Settle's still differ, for whatever reason, [reconciliation](settlement.md#matching) finds it.

## Sending one back

If a bank paid the wrong customer, an operator can send the money back ([ADR-0022](../adr/0022-a-return-is-a-payment.md)). The page for incoming payments offers it for a credited or settled payment, and asks for a reason.

```mermaid
stateDiagram-v2
    [*] --> PENDING: the money has left the customer
    [*] --> FAILED: the customer no longer has it
    PENDING --> RETURNED: the other bank confirms
    PENDING --> FAILED: the other bank refuses, or never received it
    FAILED --> [*]: it can be tried again
```

The return is an ordinary [payment to another bank](off-us-payments.md), to the account the money came from and for the whole amount. So everything about a missing answer holds for it too: it is asked about, never guessed, and the customer gets the money again only on evidence.

Two operators who press the button together make one return. The second one is told that it is being returned already, and the database would refuse it as well.

## What protects the money

| Danger | Protection |
|---|---|
| A payment credited twice | Lock on the message id, unique index on bank and message id, and one on bank and reference for credited payments |
| A credit without a payment, or the other way round | One transaction. The checks I1 and I2 compare them |
| A bank that speaks for another | Its own secret ([ADR-0017](../adr/0017-several-banks-by-configuration.md)). The sender named in the message has to be the caller |
| A payment returned twice, or to somebody else | Lock on the incoming payment, and a trigger that compares the return with it (I4) |
| A payment changed later | Trigger: a credited payment can become settled, and nothing else changes |
| A flood of messages | Limits on body size, connections, and work on money in transit at the same time ([limits](limits-explained.md#many-requests-at-once)) |

Every payment has a history that only grows: credited or rejected, settled, and other content under its id. The bank's original message is stored with it.

## Trying it

Open [Incoming](http://localhost:8080/console/incoming.html) and choose what goes wrong. Each button makes the simulated bank send real messages, and the result compares the bank's answer with the customer's balance:

| Choice | Result |
|---|---|
| Send it once | Credited |
| Lose the answers | The bank sends it again. Credited once |
| Send five copies | Credited once |
| Use a new message | The second message for the same reference is turned away |
| Name no such account | Turned away |
| Arrive too late | Turned away |

Or run `./scripts/demo-incoming.sh`. It also stops Settle, lets the bank send a payment meanwhile, and starts Settle again.

By hand, with a customer's account code from `POST /sim/accounts`:

```bash
curl -X POST http://localhost:8080/participants/SIMA/instructions -H 'Content-Type: application/json' -d '{
  "messageId": "M-1", "creationDateTime": "2026-12-31T20:00:00Z", "endToEndId": "INV-1", "amount": "10.00", "currency": "ZAR",
  "debtorName": "Lerato", "debtorAccount": "B-100", "debtorAgent": "SIMA",
  "creditorAccount": "CUST-D24CCDBE", "creditorAgent": "SETTLE", "expiryDateTime": "2030-01-01T00:00:00Z"}'
```

Send it twice: the answers are equal and the money arrives once. The simulated bank knows nothing of this message, so its next statement does not list it, and [Settlement](settlement.md#matching) shows the difference.

## Limits

- **Settle credits before it is paid.** The bank's money comes at the cut-off. Nothing limits how much a bank can owe until then.
- **A bank cannot ask for its money back.** A recall would need a message of its own and the customer's consent. An operator can return a payment, whole and not in part.
- **No screening.** A real bank checks names against sanction lists and looks for fraud before it credits.
- **An instruction without an expiry is accepted.** Its sender can never take "never received" as final.
