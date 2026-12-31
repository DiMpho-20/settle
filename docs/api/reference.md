# API reference

This page documents every endpoint of Settle, and of the simulated bank it talks to. With Settle running, the same endpoints can be tried at <http://localhost:8080/swagger-ui.html>.

**Base URL (local):** `http://localhost:8080`

**Authentication:** off by default, for local use. When Settle is [deployed](../deployment.md#what-protects-the-public-deployment):

- every endpoint needs the operator login, except the health check and the reports from other banks. Scripts send it with HTTP Basic;
- a [guest](#post-loginguest), if guests are let in, may read what the console shows, without names. Everything else answers `403`;
- a bank's report needs the `Settle-Participant-Token` header.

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
| `unauthorized` | `401` | A bank's report came without the right token |
| `request-too-large` | `413` | The body is larger than 64 KB (`settle.http.max-request-size`) |
| `not-found` | `404` | No such payment, account, bank, event or report |
| `idempotency-request-in-progress` | `409` | The first request with this key is still running. Try again after `Retry-After` seconds |
| `too-many-failed-logins` | `429` | Five logins from this address failed. `Retry-After` says for how many seconds further ones are refused |
| `repair-not-allowed` | `409` | The operator action would be unsafe or pointless. Nothing changed |
| `invalid-payment` | `422` | The request is well formed but cannot be accepted |
| `idempotency-key-reused` | `422` | The key was used before with a different request |
| `amount-out-of-range` | `422` | The amount would take a balance past what the ledger can hold (about 92 quadrillion rand) |
| `internal-error` | `500` | A bug. The log has the details under the response's `Correlation-Id` |
| `temporarily-unavailable` | `503` | Settle could not do it just now, for example because a lock or a database connection did not become free in time. Send the same request again after `Retry-After` seconds, with the same `Idempotency-Key` if it had one |
| `bank-unavailable` | `503` | A simulated bank did not answer a simulation endpoint |

Errors say what is wrong in terms of the request and never show internals. Other statuses that the web server answers by itself, such as `405` and `415`, are problem details without a `type`.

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

---

## Accounts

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
  "positions": [
    { "bankCode": "SETTLE", "payments": 1, "net": "-40.00" },
    { "bankCode": "SIMA", "payments": 1, "net": "40.00" }
  ],
  "statements": [
    {
      "bankCode": "SIMA",
      "receivedAt": "2026-12-23T09:25:11.630505Z",
      "lines": 1,
      "total": "40.01",
      "matched": 0,
      "exceptions": 1,
      "openExceptions": 1
    }
  ]
}
```

A positive `net` is money the bank receives. While a cycle is `OPEN`, the positions are what has cleared so far, without a line for Settle. A bank missing from `statements` has not delivered a usable one yet.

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

Every `kind` is explained under [Matching](../design/settlement.md#matching). `resolvedBy` is `Settle` when a later statement explained the difference.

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
| `kind` | `UNREADABLE` (not a statement), `TOO_LARGE`, or `INVALID` (not the one asked for, or it contradicts itself) |
| `reason` | Why the latest one was refused |
| `answerStart`, `answerLength` | The beginning of the latest answer and its length in characters; `null` if it was too large |
| `times`, `firstRefusedAt`, `lastRefusedAt` | How often, and since when |
| `laterWaiting` | Later cycles of the same currency that have no usable statement either. They do not wait for this one |
| `resolvedAt` | When a usable statement arrived |

---

## Operator console

What the [console](../design/operator-console.md) reads.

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
{ "loginRequired": false, "user": null, "guest": false }
```

### `POST /login/guest`

Starts a session as a guest ([what it may do](../adr/0016-guest-access.md)). It needs the CSRF token that the sign-in page sets, like every change made with a session.

**Response `204`**, with a session cookie. The session ends after 15 minutes without a request.

**Errors:** `403` without the CSRF token, `404` if guests are not let in, `429` with `Retry-After` while there are too many guests

A guest may then send `GET` to `/session`, `/ops/desk`, `/ops/payments/{id}/history`, `/ops/ledger-entries/{id}`, `/ops/settlement-cycles`, `/ops/settlement-cycles/{id}`, `/ops/reconciliation-exceptions` and `/ops/refused-statements`. Customers appear as `A customer`, operators as `an operator`, and reasons, details and texts from banks are `null`.

### `GET /login/options`

What the sign-in page offers. Needs no login: `{ "guest": true }`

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
| `name` | string | No | Defaults to the account's code |
| `currency` | string | Yes | ISO 4217 code |
| `overdraftLimit` | string | No | How far below zero it may go. Default: not at all |

**Response `201`:**

```json
{ "id": 3, "code": "CUST-D24CCDBE" }
```

### `POST /sim/accounts/{id}/deposits`

Adds synthetic money. Takes `amount` and answers `204`.

**Errors:** `400`, `404`

### `PUT /sim/banks/{code}/scenario`

Makes a simulated bank fail in a named way until it is changed. Takes `scenario` and answers `204`.

| `scenario` | What the bank does |
|---|---|
| `NORMAL` | Behaves well |
| `LOSE_ANSWER` | Pays, but Settle hears nothing |
| `STALL_ANSWER` | Pays, starts to answer, then stops halfway for 30 seconds |
| `LOSE_INSTRUCTION` | Never receives the instruction |
| `DELIVER_LATE` | Receives it after it expired |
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

---

## Simulated bank

A separate application at `http://localhost:8090`. When a token is set, everything but its health check needs the `Settle-Participant-Token` header. Bodies larger than 64 KB (`sim.max-request-size`) get `413`.

| Method and path | Purpose |
|---|---|
| `POST /instructions` | Receives a payment instruction and answers `202`. The outcome follows as a status report. Message fields are in [Off-us payments](../design/off-us-payments.md#messages) |
| `GET /instructions/{messageId}` | Status enquiry: the report, or `404` naming an instruction it never received |
| `GET /statements?currency=&from=&to=` | What the bank booked in a period. `409` while the period is not over |
| `GET /accounts/{account}` | An account's balance in cents. `B-100`, `B-200` and `B-300` exist |
| `PUT /admin/settings` | Changes `settleUrl` and `reportDelayMillis` |
| `PUT /admin/behaviour` | Chooses how it fails. The fields are in [Failure handling](../design/failure-handling.md#making-the-bank-misbehave) |

---

## Health

### `GET /actuator/health`

On both applications. `status` is `UP` when it is healthy. On Settle it is `DEGRADED`, still with `200`, while a background job has been running for too long.

### `GET /actuator/health/jobs`

On Settle. `200` normally, `503` with status `DEGRADED` and the job's name while a background job has been running for too long ([Observability](../design/observability.md#background-jobs)). Needs no login.

### `GET /actuator/prometheus`

On both applications. Every metric in Prometheus format; Settle's own are listed in [Observability](../design/observability.md#metrics).
