# API reference

This page documents every endpoint of Settle, and of the simulated bank it talks to. The same endpoints can be tried in the browser with Swagger UI.

| | Base URL | Swagger UI |
|---|---|---|
| **Live** | `https://dm20-settle.onrender.com` | [/swagger-ui.html](https://dm20-settle.onrender.com/swagger-ui.html), open to read |
| **Your own copy** | `http://localhost:8080` | <http://localhost:8080/swagger-ui.html>, and requests need no login |

**Authentication:** off by default, for local use. On the live app, and wherever Settle is [deployed](../deployment.md#what-protects-the-public-deployment) like it:

- every endpoint needs the operator login, except the health check and the reports from other banks. Scripts send it with HTTP Basic;
- a [customer](#customers) reaches `/me` with their own login, and the console's requests like a guest where guests are let in;
- a [guest](../operations/access.md), if guests are let in, may read what the console shows, without names, and pay from demo accounts of their own. Everything else answers `403`;
- what a bank sends needs the `Settle-Participant-Token` header, with that bank's own secret if it has one.

Without them the answer is `401`, or the sign-in page for a browser.

**Money:** amounts are decimal strings in major units, such as `"125.50"`, never JSON numbers.

**Ids:** payments have UUIDs. Accounts have whole numbers.

---

## Errors

Errors are RFC 9457 problem details, with content type `application/problem+json`:

```json
{
  "type": "https://settle.dev/problems/not-found",
  "title": "Not Found",
  "status": 404,
  "detail": "No account 999"
}
```

| `type` ends in | Status | Meaning |
|---|---|---|
| `invalid-request` | `400` | A header or field is missing or malformed |
| `unauthorized` | `401` | A bank's message came without the right token |
| `request-too-large` | `413` | The body is larger than 64 KB (`settle.http.max-request-size`) |
| `not-found` | `404` | No such payment, account, bank, event or report |
| `idempotency-request-in-progress` | `409` | The first request with this key is still running. Try again after `Retry-After` seconds |
| `too-many-failed-logins` | `429` | Five logins from this address failed. `Retry-After` says for how many seconds further ones are refused |
| `too-many-requests` | `429` | This address sent more than its [limit](../operations/access.md#limits-for-each-address). `Retry-After` says when it can go on |
| `scenario-unavailable` | `409` | The failure lab cannot show this failure with this bank |
| `method-not-allowed`, `not-acceptable`, `unsupported-media-type` | `405`, `406`, `415` | The request does not fit the endpoint |
| `repair-not-allowed` | `409` | The operator action would be unsafe or pointless. Nothing changed |
| `money-on-its-way` | `409` | The account cannot be deleted yet, because a payment could still come back to it |
| `account-closed` | `409` | The account is closed and takes no more entries |
| `too-many-sign-ups`, `too-many-payments` | `429` | A [limit for customers](../design/customer-accounts.md#limits) is reached. Try again after `Retry-After` seconds |
| `invalid-sign-up` | `422` | Something in the sign-up form cannot be used. `field` says what |
| `invalid-payment` | `422` | The request is well formed but cannot be accepted |
| `idempotency-key-reused` | `422` | The key was used before with a different request |
| `message-id-reused` | `409` | A bank used the id of an earlier instruction for a different one. Nothing was credited |
| `amount-out-of-range` | `422` | The amount would take a balance past what the ledger can hold (about 92 quadrillion rand) |
| `internal-error` | `500` | A bug. The log has the details under the response's `Correlation-Id` |
| `temporarily-unavailable` | `503` | Settle could not do it just now, for example because a lock or a database connection did not become free in time. Send the same request again after `Retry-After` seconds, with the same `Idempotency-Key` if it had one |
| `bank-unavailable` | `503` | A simulated bank did not answer a simulation endpoint |

Errors say what is wrong in terms of the request and never show internals.

**Requests are read strictly.** All of these get `400` with the name of the field:

- text that is not a JSON string, for example `"amount": 1.5`;
- control characters in text, except line breaks and tabs;
- a whole number with a fraction, or one that is out of range;
- a field that does not exist, so that a misspelled `reference` is not silently lost. Only messages from banks may have extra fields.

---

## Payments

### `POST /payments`

Submits a payment, at most once per key. The full contract is in [Payments API and idempotency](../design/payments-api.md).

| Header | Required | Notes |
|---|---|---|
| `Idempotency-Key` | Yes | 1 to 255 printable ASCII characters without spaces. A UUID is a good choice |
| `Correlation-Id` | No | Finds the payment's log lines later. 1 to 64 letters, digits, dots, dashes or underscores; otherwise Settle makes one up. Every response of Settle returns one |

| Field | Type | Required | Notes |
|---|---|---|---|
| `payerAccountId` | number | Yes | A customer account at Settle |
| `payeeAccountId` | number | One of these two | Pays another Settle account |
| `beneficiary` | object | One of these two | Pays an account at another bank: `bankCode`, `accountNumber` and an optional `name` |
| `amount` | string | Yes | Positive, with no more decimals than the currency has |
| `currency` | string | Yes | ISO 4217 code, such as `ZAR` |
| `reference` | string | No | At most 140 characters |

**Response `202`**, for a payment to another bank that is still on its way:

```json
{
  "id": "c154f3a7-9fca-40e8-8b98-ff171a2f8b01",
  "state": "ACCEPTED",
  "payerAccountId": 3,
  "payeeAccountId": null,
  "beneficiary": { "bankCode": "SIMA", "accountNumber": "B-100", "name": "Carol" },
  "amount": "40.00",
  "currency": "ZAR",
  "reference": "invoice 1001",
  "rejectionReason": null,
  "createdAt": "2026-12-22T14:24:28.679614Z",
  "correlationId": "order-4711"
}
```

**Response `201`**, when the outcome is already final: `COMPLETED`, or `REJECTED` with a `rejectionReason` such as `INSUFFICIENT_FUNDS`. A rejected payment is stored and moves no money.

Both carry `Location: /payments/{id}` and `Idempotent-Replayed`, which is `true` when the stored response of an earlier request is returned.

**Errors:** `400` `invalid-request`; `409` `idempotency-request-in-progress`; `422` `invalid-payment` (for example an unknown account or bank, or payer and payee are the same) or `idempotency-key-reused`; `503` `temporarily-unavailable`

### `GET /payments/{id}`

Returns the payment in the same shape. `state` is one of the states in the [domain model](../architecture/domain-model.md).

**Errors:** `404`

### `GET /payments`

Payments page by page, the newest first. All parameters are optional and can be combined.

| Parameter | Finds payments |
|---|---|
| `state` | in this state. Can be given several times |
| `from`, `to` | made at or after `from` and before `to` (ISO 8601) |
| `payerAccountId`, `payeeAccountId`, `accountId` | paid by, to, or either |
| `bank` | to this bank |
| `reference` | whose reference begins like this, in any case |
| `order` | `newest` (default) or `oldest` first |
| `limit` | 1 to 100 on each page, 25 by default |
| `cursor` | after the last page: its `next` |

**Response `200`:**

```json
{
  "items": [
    {
      "id": "c154f3a7-9fca-40e8-8b98-ff171a2f8b01",
      "state": "CLEARED",
      "payerAccountId": 3,
      "payer": "Alice",
      "payeeAccountId": null,
      "payee": "SIMA B-100",
      "payeeBank": "SIMA",
      "amount": "40.00",
      "currency": "ZAR",
      "reference": "invoice 1001",
      "rejectionReason": null,
      "returnsIncomingPayment": null,
      "createdAt": "2026-12-22T14:24:28.679614Z",
      "updatedAt": "2026-12-22T14:24:30.102117Z"
    }
  ],
  "next": "AAZAAbQ0c..."
}
```

`next` is `null` on the last page. A page begins after the last row of the one before, so payments that arrive meanwhile neither repeat nor hide any.

**Errors:** `400`

---

## Accounts

### `GET /accounts`

Customers' accounts, the newest first, in pages like those of payments: `id`, `code`, `name`, `currency` and `balance`. `search` is the beginning of a name or an account code.

### `GET /accounts/{id}/statement`

What moved on a customer's account, the newest first. Takes `from`, `to`, `limit` and `cursor`. Returns the `account`, `next`, and `lines`:

```json
{
  "id": 41,
  "at": "2026-12-22T14:24:28.679614Z",
  "type": "PAYMENT_ACCEPTED",
  "direction": "DEBIT",
  "amount": "40.00",
  "balanceAfter": "60.00",
  "description": "Payment to",
  "counterparty": "SIMA B-100",
  "reference": "invoice 1001",
  "paymentId": "c154f3a7-9fca-40e8-8b98-ff171a2f8b01"
}
```

`direction` is `DEBIT` if money left the account. `balanceAfter` comes from the ledger's entries, not from a stored number.

**Errors:** `400`, `404` (also for Settle's own accounts)

### `GET /accounts/{id}`

Returns an account with its balance as the account holder sees it.

**Response `200`:**

```json
{
  "id": 3,
  "code": "CUST-D24CCDBE",
  "name": "Alice",
  "type": "LIABILITY",
  "currency": "ZAR",
  "balance": "0.00",
  "floor": "0.00",
  "version": 0
}
```

`floor` is the lowest balance allowed, or `null` if there is none. `version` counts the changes to the balance.

**Errors:** `404`

---

## Reports from other banks

### `POST /participants/{code}/status-reports`

Called by a bank to say what happened to an instruction. Safe to repeat: a `messageId` is applied once.

| Field | Type | Required | Notes |
|---|---|---|---|
| `messageId` | string | Yes | Identifies this report |
| `creationDateTime` | string | No | ISO 8601 time |
| `originalMessageId` | string | Yes | The instruction it answers |
| `originalEndToEndId` | string | Yes | The payment it answers |
| `transactionStatus` | string | Yes | `ACSC` paid, `PDNG` not decided yet, `RJCT` rejected |
| `statusReason` | string | With `RJCT` | Such as `AC01`, unknown account |
| `additionalInformation` | string | No | Free text |

**Response `200`:**

```json
{
  "result": "UNMATCHED",
  "paymentId": null,
  "paymentState": null,
  "detail": "no instruction none sent to SIMA"
}
```

| `result` | Meaning |
|---|---|
| `APPLIED` | The payment changed |
| `IGNORED` | Recorded, but it changes nothing |
| `DUPLICATE` | This message was already handled |
| `CONFLICT` | It contradicts the payment's final outcome. Recorded for an operator |
| `UNMATCHED` | Settle sent this bank no such instruction |

**Errors:** `400` (invalid report), `401` (missing or wrong token, when deployed; the body is not read), `404` (unknown bank)

---

## Payments from other banks

How they work, and what a bank should do without an answer, is in [Incoming payments](../design/incoming-payments.md).

### `POST /participants/{code}/instructions`

A bank asks Settle to credit one of its customers. Safe to repeat: the same message gets the same answer, and one reference is credited once.

| Field | Type | Required | Notes |
|---|---|---|---|
| `messageId` | string | Yes | Names the message. At most 100 characters. Repeat it when sending again |
| `creationDateTime` | string | No | ISO 8601 time |
| `endToEndId` | string | Yes | The bank's reference for the payment. At most 100 characters |
| `amount`, `currency` | string | Yes | A decimal string such as `"10.00"`, and an ISO 4217 code |
| `debtorAccount`, `debtorName` | string | No | Who pays. At most 100 and 140 characters |
| `debtorAgent` | string | Yes | The sending bank. Has to be `{code}` |
| `creditorAccount` | string | Yes | The customer's account code, such as `CUST-D24CCDBE` |
| `creditorName` | string | No | |
| `creditorAgent` | string | Yes | `SETTLE` |
| `remittanceInformation` | string | No | At most 140 characters |
| `expiryDateTime` | string | No | Settle credits nothing that arrives at or after this time. Without it, the bank can never rely on "never received" |

**Response `200`**, a status report with Settle's decision:

```json
{
  "messageId": "RPT-0c0e3f6e-4c0f-4b51-9d56-5d2f3b3e0f7e",
  "creationDateTime": "2026-12-31T20:00:01.204518Z",
  "originalMessageId": "M-1",
  "originalEndToEndId": "INV-1",
  "transactionStatus": "ACSC",
  "statusReason": null,
  "additionalInformation": null
}
```

`transactionStatus` is `ACSC` (credited) or `RJCT`, with the [reason](../design/incoming-payments.md#rejection) in `statusReason`.

**Errors:** `400` (not an instruction to Settle; nothing is stored), `401`, `404` (unknown bank), `409` `message-id-reused`, `413`, `503` (nothing was decided; send the same message again)

### `GET /participants/{code}/instructions/{messageId}`

What became of an instruction. Needs the bank's token as well.

**Response `200`:** the same status report as before.

**Response `404`:** `{ "originalMessageId": "M-1" }`. Settle never received it. After its expiry that is final.

### `GET /ops/incoming-payments`

For operators: the last 50 incoming payments, newest first. `?reference=` finds those with this message id or end-to-end id.

**Response `200`:**

```json
[
  {
    "id": "6b2c5a0e-5a0b-4d7e-9a35-3f0d8a1c7e21",
    "bankCode": "SIMA",
    "state": "CREDITED",
    "amount": "10.00",
    "currency": "ZAR",
    "debtorName": "Lerato",
    "creditor": "Sipho",
    "creditorAccount": "CUST-D24CCDBE",
    "reference": null,
    "messageId": "M-1",
    "endToEndId": "INV-1",
    "reasonCode": null,
    "reason": null,
    "expiresAt": "2030-01-01T00:00:00Z",
    "decidedAt": "2026-12-31T20:00:01.204518Z",
    "settlementCycleId": 4
  }
]
```

### `GET /ops/incoming-payments/{id}`

One of them: the `payment` as above; `events`, its history with `at`, `what` (`CREDITED`, `REJECTED`, `SETTLED` or `REUSED_ID`) and `detail`; and `entries`, the [ledger entry](#get-opsledger-entriesid) that credited it. `returns` lists the attempts to send it back.

**Errors:** `404`

### `POST /ops/incoming-payments/{id}/return`

Sends the whole amount back to the account it came from, as a payment of its own ([how](../design/incoming-payments.md#sending-one-back)). Needs an `Idempotency-Key`, and `operator` and `reason` as [below](#operations).

**Response `202`** while the other bank has not confirmed it, or `201` if it failed at once:

```json
{
  "paymentId": "0d6c0f8e-7a4f-4c38-9a0e-5f1f6a7f3c11",
  "state": "PENDING",
  "failure": null,
  "requestedBy": "Dineo",
  "reason": "Sent to the wrong customer",
  "requestedAt": "2027-01-01T10:15:02.118204Z"
}
```

`state` is `PENDING`, `RETURNED` or `FAILED` with the payment's reason in `failure`. After `FAILED` the customer has the money, and it can be tried again.

**Errors:** `400`, `404`, `409` (it was never credited, is being returned, or was returned; or the bank did not say where it came from), `422`, `503`

---

## Operations

For the people who look after payments. The rules behind the repairs are in [Outbox](../design/outbox.md#what-operators-can-do). Lists hold at most 100 items.

Every `POST` here needs:

| Field | Type | Required | Notes |
|---|---|---|---|
| `operator` | string | Without a login | Who is acting, at most 100 characters. With a login it is the name that signed in: leave it out, or send the same name. Another name answers `400` |
| `reason` | string | Yes | Why, at most 500 characters |

Leaving one out answers `422`.

### `GET /ops/unresolved-payments`

Payments still in flight, oldest first. `olderThanSeconds` (default `60`) hides newer ones.

**Response `200`:**

```json
[
  {
    "paymentId": "b8075caf-23dc-46cb-b502-904f8235ddce",
    "state": "UNKNOWN",
    "bankCode": "SIMA",
    "amount": "40.00",
    "currency": "ZAR",
    "createdAt": "2026-12-22T14:24:33.321685Z",
    "ageSeconds": 3,
    "delivery": "TIMEOUT",
    "lastEnquiry": "NOT_RECEIVED",
    "enquiries": 1,
    "nextCheckAt": "2026-12-22T14:24:39.177589Z",
    "explanation": "not received so far; reversed once the instruction can no longer arrive"
  }
]
```

### `POST /ops/payments/{id}/resolution`

Ends an `UNKNOWN` payment on the operator's word. Takes `outcome` (`CLEARED` or `REVERSED`) besides `operator` and `reason`, and returns the payment.

**Errors:** `400` (no valid `outcome`), `404`, `409` (the payment is not `UNKNOWN`, or its instruction can still arrive)

### `GET /ops/payments/{id}/actions`

What operators did to this payment. An unknown payment gives an empty list.

**Response `200`:**

```json
[
  {
    "action": "REVIEW_CONFLICT",
    "paymentId": "48df6aa6-e462-4d70-a8a0-49eaa957e56f",
    "messageId": "RPT-a5012177-dc64-4e61-bb5c-5ab967d58cb6",
    "operator": "Dineo",
    "reason": "Called the bank",
    "performedAt": "2026-12-22T14:24:36.496735Z"
  }
]
```

`action` is `RETRY_DELIVERY`, `CLEAR`, `REVERSE` or `REVIEW_CONFLICT`. Only the last has a `messageId`.

### `GET /ops/dead-letters`

Instructions Settle stopped trying to deliver, newest first.

**Response `200`:**

```json
[
  {
    "eventId": 3,
    "paymentId": "b8075caf-23dc-46cb-b502-904f8235ddce",
    "paymentState": "UNKNOWN",
    "attempts": 4,
    "error": "expires before the next attempt: TIMEOUT: no complete answer within 2000 ms",
    "createdAt": "2026-12-22T14:24:33.321685Z",
    "diedAt": "2026-12-22T14:24:48.523021Z"
  }
]
```

### `POST /ops/dead-letters/{eventId}/retry`

Queues the instruction again. Returns its `eventId` and `status`.

**Errors:** `404`, `409` (the instruction expired, the payment has ended, or the event is not a dead letter)

### `GET /ops/conflicting-reports`

Reports Settle did not use because they cannot be right as they are, newest first. `kind` is `OUTCOME` (it contradicts the final outcome), `REUSED_ID` (the bank used this id before for something else) or `TWO_PAYMENTS` (its two references name different payments). `reviewedBy` and `review` are `null` until someone deals with it.

**Response `200`:**

```json
[
  {
    "reportId": 118,
    "kind": "OUTCOME",
    "messageId": "RPT-a5012177-dc64-4e61-bb5c-5ab967d58cb6",
    "paymentId": "48df6aa6-e462-4d70-a8a0-49eaa957e56f",
    "bankCode": "SIMA",
    "reportedStatus": "RJCT",
    "detail": "payment already CLEARED, but SIMA reports RJCT",
    "receivedAt": "2026-12-22T14:24:32.019233Z",
    "reviewedBy": null,
    "review": null
  }
]
```

### `POST /ops/conflicting-reports/{messageId}/review`

Records that someone has dealt with the report. It moves no money. Returns the recorded action.

Different banks can use the same message id, and a reused id gives several reports. Then `?reportId=` says which one is meant.

**Errors:** `404`, `409` (already reviewed, or several reports have this id and `reportId` is missing)

---

## Settlement and reconciliation

How cycles and matching work is in [Settlement and reconciliation](../design/settlement.md).

### `GET /ops/settlement-cycles`

The last 50 cycles, newest first, in the same form as the next endpoint.

### `GET /ops/settlement-cycles/{id}`

One cycle: what each bank is paid, and how its statement compares.

**Response `200`:**

```json
{
  "id": 1,
  "currency": "ZAR",
  "businessDate": "2026-12-23",
  "opensAt": "2026-12-23T09:24:50Z",
  "closesAt": "2026-12-23T09:25:00Z",
  "status": "SETTLED",
  "settledAt": "2026-12-23T09:25:01.611771Z",
  "journalEntryId": 4,
  "centralBank": {
    "state": "CONFIRMED", "attempts": 0, "problem": null, "askedAt": "2026-12-23T09:25:01.480112Z",
    "nextAttemptAt": null, "confirmedAt": "2026-12-23T09:25:01.590340Z"
  },
  "positions": [
    { "bankCode": "SETTLE", "own": true, "payments": 1, "outgoing": "40.00", "incomingPayments": 1, "incoming": "25.00", "net": "-15.00" },
    { "bankCode": "SIMA", "own": false, "payments": 1, "outgoing": "40.00", "incomingPayments": 1, "incoming": "25.00", "net": "15.00" }
  ],
  "statements": [
    {
      "bankCode": "SIMA",
      "receivedAt": "2026-12-23T09:25:11.630505Z",
      "lines": 2,
      "total": "65.01",
      "matched": 1,
      "exceptions": 1,
      "openExceptions": 1
    }
  ]
}
```

`centralBank` is the request to move the money: `ASKING` without an answer, `REFUSED`, or `CONFIRMED`, which settles the cycle. It is `null` while the cycle takes payments, and if nothing cleared in it. `outgoing` is what Settle's customers paid to the bank's in `payments`, and `incoming` what came back in `incomingPayments`. A positive `net` is money the bank receives, a negative one what it pays. `total` adds up all lines of a statement, whatever their direction. While a cycle is `OPEN`, the positions are what has cleared so far, without a line for Settle. A bank missing from `statements` has not delivered a usable one yet.

**Errors:** `404`

### `GET /ops/reconciliation-exceptions`

Differences between a bank's statement and Settle's payments, at most 100. Only open ones, unless `?includeResolved=true` is added. `?cycleId=` limits them to one cycle.

**Response `200`:**

```json
[
  {
    "id": 1,
    "kind": "AMOUNT_MISMATCH",
    "reason": "the bank booked 4001 minor units, the payment is 4000",
    "bankCode": "SIMA",
    "cycleId": 1,
    "paymentId": "f3c33b72-e07f-4954-9889-917c1fc6e18b",
    "incomingPaymentId": null,
    "paymentState": "SETTLED",
    "paymentAmount": "40.00",
    "entryReference": "SIMA-1",
    "bookedAmount": "40.01",
    "currency": "ZAR",
    "bookedAt": "2026-12-23T09:24:52.384003Z",
    "raisedAt": "2026-12-23T09:25:11.630505Z",
    "resolvedBy": null,
    "resolution": null,
    "resolvedAt": null
  }
]
```

Every `kind` is explained under [Matching](../design/settlement.md#matching). A difference about a payment from the bank has an `incomingPaymentId` instead of a `paymentId`. `resolvedBy` is `Settle` when a later statement explained the difference.

### `POST /ops/reconciliation-exceptions/{id}/resolution`

Closes an exception. Takes `operator` and `reason`, moves no money, and returns the exception with `resolvedBy`, `resolution` and `resolvedAt` filled in.

**Errors:** `400`, `404`, `409` (already resolved)

### `GET /ops/refused-statements`

Statements that a bank sent and Settle could not use, at most 100. Only those with no usable one since, unless `?includeResolved=true` is added.

**Response `200`:**

```json
[
  {
    "bankCode": "SIMA",
    "cycleId": 1,
    "currency": "ZAR",
    "businessDate": "2026-12-28",
    "kind": "TOO_LARGE",
    "reason": "HTTP 200 with an answer of more than 10485760 bytes",
    "answerStart": null,
    "answerLength": null,
    "firstRefusedAt": "2026-12-28T20:30:54.202812Z",
    "lastRefusedAt": "2026-12-28T20:31:04.219318Z",
    "times": 2,
    "laterWaiting": 2,
    "resolvedAt": null
  }
]
```

| Field | Holds |
|---|---|
| `kind` | `UNREADABLE` (not a statement), `TOO_LARGE`, `INVALID` (not the one asked for, or it contradicts itself), or `LOST` (the bank no longer has its books for that period) |
| `reason` | Why the latest one was refused |
| `answerStart`, `answerLength` | The beginning of the latest answer and its length in characters; `null` if it was too large |
| `times`, `firstRefusedAt`, `lastRefusedAt` | How often, and since when |
| `laterWaiting` | Later cycles of the same currency that have no usable statement either. They do not wait for this one |
| `resolvedAt` | When a usable statement arrived |

---

## Operator console

What the [console](../design/operator-console.md) reads.

### `GET /ops/overview`

Settle in numbers, without anybody's name.

| Field | Holds |
|---|---|
| `now` | Settle's own clock |
| `payments`, `incoming` | How many were made or received in the last 24 hours, by the state they are in now |
| `returned` | How many of those payments send an incoming payment back |
| `inTransit` | Money taken from payers with no outcome yet, per currency |
| `waiting` | What waits: payments by state (`inFlight`), the outbox, and what needs a person (`deadLetters`, `unreviewedConflicts`, `openExceptions`, `refusedStatements`) |
| `cycles` | The settlement cycles that take payments now, with `closesAt` and how many `payments` they have |
| `settled` | The cycle that was settled last, or `null` |

### `GET /ops/banks`

Every bank with its `health` now and its `activity` in the last 24 hours.

```json
[
  {
    "code": "SIMA",
    "name": "Simulated Bank A",
    "health": {
      "reachable": true,
      "answerMs": 7,
      "about": { "bankCode": "SIMA", "keepsBooks": true, "booksSince": "2027-01-02T09:00:00Z", "profile": "RELIABLE", "asUsual": true }
    },
    "activity": {
      "outgoing": { "CLEARED": 3, "REVERSED": 1 },
      "incoming": { "CREDITED": 2 },
      "owed": [{ "amount": "750.00", "currency": "ZAR" }]
    }
  }
]
```

`about` is `null` while the bank does not answer, and `asUsual` is `false` while it was told to fail. `owed` is what has cleared and not been settled: positive if Settle pays the bank.

### `GET /ops/banks/{code}/messages`

The latest 20 messages in both directions, newest first, each with `at`, `kind` (`INSTRUCTION`, `ENQUIRY`, `REPORT` or `PAYMENT`), `what` came of it, `durationMs` and `paymentId`.

**Errors:** `404` (unknown bank)

### `GET /ops/desk`

| Field | Holds |
|---|---|
| `now` | Settle's own clock |
| `inTransit` | Money taken from payers with no outcome yet, per currency |
| `open` | Unreviewed conflicts, then payments in flight, each with what may be done about it (`canResolve`, `resolvableFrom`, `retryableEvent`) |
| `finished` | The last 20 finished payments |
| `refusedStatements` | What `GET /ops/refused-statements` returns |

### `GET /ops/payments/{id}/history`

The `payment`; `events`, everything recorded about it, in order; `entries`, its [ledger entries](#get-opsledger-entriesid), oldest first; and `settlementCycleId`, which is `null` until it has cleared.

**One event:**

```json
{
  "at": "2026-12-22T14:24:28.711742Z",
  "kind": "DELIVERY",
  "what": "DELIVERED",
  "durationMs": 25,
  "outcome": null,
  "detail": null,
  "operator": null
}
```

`kind` is `STATE`, `DELIVERY`, `ENQUIRY`, `REPORT` or `OPERATOR`.

**Errors:** `404`

### `GET /ops/ledger-entries/{id}`

One ledger entry. Each line has either a `debit` or a `credit`.

**Response `200`:**

```json
{
  "id": 16,
  "type": "SETTLEMENT",
  "currency": "ZAR",
  "createdAt": "2026-12-29T14:43:34.618211Z",
  "lines": [
    { "account": "Due to SIMA ZAR", "debit": "12400.00", "credit": null },
    { "account": "Settlement account at the central bank ZAR", "debit": null, "credit": "12400.00" }
  ]
}
```

**Errors:** `404`

### `GET /session`

Whether a login is required here, and who is signed in. Locally:

```json
{ "loginRequired": false, "user": null, "guest": false, "customer": false }
```

`guest` means that the answers leave out who the customers are. It is also true for a `customer`, who has an account of their own under `/me`.

### `POST /login/guest`

Starts a session as a guest ([what it may do](../operations/access.md)). It needs the CSRF token that the sign-in page sets, like every change made with a session.

**Response `204`**, with a session cookie. The session ends after 15 minutes without a request.

**Errors:** `403` without the CSRF token, `404` if guests are not let in, `429` with `Retry-After` while there are too many guests

What the console's pages load is then readable. Customers appear as `A customer`, operators as `an operator`, and reasons, references, details and texts from banks are `null`. Lists show the guest's own accounts and payments in full.

### `GET /login/options`

What the sign-in page offers. Needs no login: `{ "guest": true, "login": true, "signUp": true }`. `login` is `false` when this Settle asks nobody for one.

### Customers

Only where a login is required. What a customer sends is always about their own account, which comes from the login.

| Request | Answer |
|---|---|
| `POST /sign-up` with `{ "firstName": "Thandi", "email": "thandi@example.com", "password": "…" }` | `204`, also if the email was known. Needs no login, but the CSRF token. Errors: `404` where sign-up is closed, `422`, `429` |
| `GET /me` | `{ "firstName": "Thandi", "email": "thandi@example.com", "since": "2027-01-02T09:15:00Z", "accountNumber": "CUST-12B42C2474", "balance": "1000.00", "onItsWay": "0.00", "currency": "ZAR", "banks": [{ "code": "SIMA", "name": "Simulated Bank A" }] }` |
| `GET /me/payments` | `{ "items": […], "next": … }`, newest first. Each has an `id`, `direction` (`OUT`, `IN` or `OPENING`), `state`, `amount`, `bank`, `account`, `note`, `rejectionReason`, `at` and `sentBack`. Optional: `show` (`ALL`, `IN`, `OUT`, `ON_ITS_WAY`, `FAILED`), `search` for part of an account number, bank code or note, `limit` up to 100, and `cursor` with the `next` of the page before |
| `GET /me/payments/{id}` | The `payment`, its `events` and its ledger `entries`, without the names of others. `404` for a payment that is not the customer's |
| `GET /me/statement` | Movements in the ledger, newest first: `id`, `at`, `type`, `direction` (`DEBIT` or `CREDIT`), `amount`, `balanceAfter` and the `payment` they belong to. Optional: `from`, `to`, `limit`, `cursor` |
| `POST /me/payments` with `{ "bank": "SIMA", "accountNumber": "B-100", "amount": "250.00", "note": "Rent" }` | `201` if the outcome is final, `202` while it is on its way. Without a `bank` the money goes to another customer. The `note` is optional, up to 140 characters, and only the sender sees it. Needs an `Idempotency-Key`, which works as for `POST /payments` |
| `POST /me/password` with `{ "password": "…", "newPassword": "…" }` | `204`, and every other session of the customer ends. Errors: `422` for a wrong password or one that is too short, `429` |
| `POST /me/deletion` with `{ "password": "…" }` | `204`, and the customer is forgotten. Errors: `409` while a payment is on its way, `422` for a wrong password, `429` |

### `GET /ops/invariants`

Checks the whole database now. Healthy books answer:

```json
{ "violations": [] }
```

A violation has an `invariantId`, a `description` and a `detail`. The ids are explained in [Invariants](../architecture/invariants.md).

---

## Simulation

Only for trying Settle out. `settle.simulation.endpoints-enabled=false` turns all of these off.

### `POST /sim/accounts`

Opens a customer account.

| Field | Type | Required | Notes |
|---|---|---|---|
| `name` | string | No | 1 to 140 characters, not only spaces. Defaults to the account's code |
| `currency` | string | Yes | ISO 4217 code of a currency with amounts, so not `XXX` or `XAU` |
| `overdraftLimit` | string | No | How far below zero it may go. Default: not at all |

**Response `201`:**

```json
{ "id": 3, "code": "CUST-D24CCDBE" }
```

### `POST /sim/accounts/{id}/deposits`

Adds synthetic money to a customer's account.

| Header | Required | Notes |
|---|---|---|
| `Idempotency-Key` | Yes | As for [payments](#post-payments). The same deposit with the same key is credited once |

Takes `amount`, a positive decimal string, and answers `204` with `Idempotent-Replayed`.

**Errors:** `400`; `404` if there is no such account; `422` if the amount is zero, if the key was used for a different deposit, or if the account is not a customer's. Settle's own accounts, such as money in transit, never take deposits

### `GET /sim/lab`

What the failure lab can run with the bank in `?bank=`, and how long it takes with the settings of this installation. Guests may ask.

**Response `200`:**

```json
{
  "bank": "SIMA",
  "keepsBooks": true,
  "account": "B-200",
  "amount": "250.00",
  "instructionLifetimeSeconds": 20,
  "scenarios": [
    { "scenario": "LOSE_ANSWER", "available": true, "unavailableBecause": null, "expectedSeconds": 3, "givesUpAfterSeconds": 99 }
  ]
}
```

`keepsBooks` is `null` if the bank does not answer.

**Errors:** `404` (unknown bank)

### `POST /sim/lab/runs`

Starts a run: one payment of a new account, whose instruction alone meets the failure. Takes `bank` and `scenario` (the names [below](#put-simbankscodescenario), except `NORMAL`). Guests may start every run but `CRASH_BANK`.

**Response `202`:** `paymentId`, `scenario`, `expectedSeconds`, `givesUpAfterSeconds`. Follow it with `GET /ops/payments/{id}/history`.

**Errors:** `400`, `404` (unknown bank), `409` `scenario-unavailable` with the reason in `detail`, `503` (the bank does not answer)

### `GET /sim/lab/runs/{paymentId}/books`

Both sides' books: `timesPaid` (how often the bank credited this payment), `payerStarted`, `payerHas`, and `violations` of the invariants.

**Errors:** `404` if the lab did not make that payment, `503`

### `GET /sim/central-bank`

How the simulated central bank behaves (`scenario`, `requests`), and in `holdings` what its settlements have moved for each bank.

### `PUT /sim/central-bank/behaviour`

Makes the next requests to settle fail. Takes `scenario` and `requests` (1 to 100, default 1), and answers with the same as `GET`.

| `scenario` | What the central bank does |
|---|---|
| `NORMAL` | Moves the money and confirms |
| `LOSE_ANSWER` | Moves the money, but the answer is lost |
| `STAY_SILENT` | Does nothing and does not answer |
| `REFUSE` | Refuses |

**Errors:** `400`

### `GET /sim/banks`

The simulated banks: `[{ "code": "SIMA", "name": "Simulated Bank A" }, ...]`

### `PUT /sim/banks/{code}/scenario`

Makes a simulated bank fail in a named way for every payment until it is changed. Takes `scenario` and answers `204`.

| `scenario` | What the bank does |
|---|---|
| `NORMAL` | Behaves well |
| `LOSE_ANSWER` | Pays, but Settle hears nothing |
| `STALL_ANSWER` | Pays, starts to answer, then stops halfway for 30 seconds |
| `LOSE_INSTRUCTION` | Never receives the instruction |
| `DELIVER_LATE` | Receives it after it expired |
| `BANK_DOWN` | Answers payments and enquiries with an error, until it is changed. In a run of the lab only payments, and for a few seconds |
| `CRASH_BANK` | Stops right after paying |
| `ANSWER_TWICE` | Sends the same report twice |
| `CONTRADICT` | Reports one outcome, then the opposite |

**Errors:** `400`, `404` (unknown bank), `503`

### `GET /sim/banks/{code}/accounts/{account}`

What the bank's own books say. The balance is in cents.

**Response `200`:**

```json
{ "account": "B-100", "balanceMinorUnits": 0 }
```

**Errors:** `404` (unknown bank), `503` (also for an account the bank does not have)

### `POST /sim/banks/{code}/payments`

Makes a simulated bank send a payment to a customer of Settle. It goes on by itself until it knows the outcome.

| Field | Type | Required | Notes |
|---|---|---|---|
| `creditorAccount` | string | Yes | Such as `CUST-D24CCDBE` |
| `amount` | string | Yes | |
| `debtorName`, `reference` | string | No | |
| `endToEndId` | string | No | The bank's reference. Use one twice to ask for the same payment again |
| `copies` | number | No | How often the message is sent at once, 1 to 20 |
| `answersLost` | number | No | How many of Settle's answers never reach the bank |
| `lifetimeMillis` | number | No | How long until it expires. `0` makes it arrive too late |

**Response `202`:**

```json
{ "messageId": "MSG-7d1f...", "endToEndId": "E2E-7d1f...", "state": "SENT", "reason": null }
```

**Errors:** `400`, `404` (unknown bank), `503`

### `GET /sim/banks/{code}/payments/{messageId}`

What that bank knows about it: `state` is `SENT`, `CREDITED`, `REJECTED` (with a `reason`) or `NOT_RECEIVED`.

**Errors:** `404`, `503`

---

## Simulated bank

A separate application, at `http://localhost:8090` for Bank A and `http://localhost:8091` for Bank B. When a token is set, everything but its health check needs the `Settle-Participant-Token` header. Bodies larger than 64 KB (`sim.max-request-size`) get `413`.

| Method and path | Purpose |
|---|---|
| `POST /instructions` | Receives a payment instruction and answers `202`. The outcome follows as a status report. Message fields are in [Off-us payments](../design/off-us-payments.md#messages) |
| `GET /instructions/{messageId}` | Status enquiry: the report, or `404` naming an instruction it never received |
| `POST /payments`, `GET /payments/{messageId}` | Sends a payment to Settle, and says what became of it |
| `GET /statements?currency=&from=&to=` | What the bank booked in a period, in both directions. `409` while the period is not over, `410` if the bank restarted since it began and kept no journal |
| `GET /about` | Its code, whether its books survive a restart (`keepsBooks`), and since when they are complete |
| `GET /credits/{endToEndId}` | How often it credited a payment from Settle |
| `GET /accounts/{account}` | An account's balance in cents. `B-100`, `B-200` and `B-300` exist |
| `PUT /admin/settings` | Changes `settleUrl` and `reportDelayMillis` |
| `PUT /admin/behaviour` | Chooses how it fails. The fields are in [Failure handling](../design/failure-handling.md#making-the-bank-misbehave) |
| `PUT /admin/behaviour/references/{reference}` | The same for payments with this reference, for 15 minutes |

---

## Health

### `GET /actuator/health`

On both applications. `status` is `UP` when it is healthy. On Settle it is `DEGRADED`, still with `200`, while a background job has been running for too long.

### `GET /actuator/health/jobs`

On Settle. `200` normally, `503` with status `DEGRADED` and the job's name while a background job has been running for too long ([Observability](../design/observability.md#background-jobs)). Needs no login.

### `GET /actuator/prometheus`

On both applications. Every metric in Prometheus format; Settle's own are listed in [Observability](../design/observability.md#metrics).
