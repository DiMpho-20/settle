# Payments API and idempotency contract

How a payment is submitted. Lists of payments and account statements are in the [API reference](../api/reference.md#get-payments).

Phase 3 scope: on-us transfers (both accounts held in Settle). [Off-us payments](off-us-payments.md) through the switch use the same endpoints since Phase 4 and return `202 Accepted` while the payment is in flight.

## Endpoints

### `POST /payments`

Headers:

| Header | Required | Notes |
|---|---|---|
| `Idempotency-Key` | yes | Client-generated, 1–255 printable ASCII characters (a UUID is recommended). Missing or malformed → `400` |
| `Content-Type` | yes | `application/json` |

Body:

```json
{
  "payerAccountId": 12,
  "payeeAccountId": 34,
  "amount": "125.50",
  "currency": "ZAR",
  "reference": "invoice 1001"
}
```

- `amount` is a **decimal string in major units**, never a JSON number, so no client or parser converts it through binary floating point. It must be positive and have no more decimal places than the currency allows.
- `reference` is optional free text (max 140 characters), without control characters other than line breaks and tabs.
- A field that is not listed here is refused with `400`, so a misspelled one is not silently ignored.

Responses:

| Status | When | Body |
|---|---|---|
| `201 Created` | Payment recorded. `state` is `COMPLETED` (money moved) or `REJECTED` (e.g. insufficient funds; no money moved) | Payment resource, `Location: /payments/{id}` |
| `400 Bad Request` | Missing/invalid `Idempotency-Key`, malformed JSON, invalid amount | Problem details |
| `409 Conflict` | A request with the same key is still being processed and did not finish within the wait limit | Problem details, `Retry-After: 1` |
| `422 Unprocessable Content` | Same key reused with a different request body; or an account does not exist; or payer and payee are the same account; or currency mismatch | Problem details |
| `503 Service Unavailable` | A lock or a database connection did not become free in time ([ADR-0014](../adr/0014-every-wait-for-the-database-is-bounded.md)). Safe to repeat with the same key | Problem details, `Retry-After: 2` |

A rejected payment is still a payment: it is stored, has an id, and is returned again on replay. Validation failures (`400`, `422`) create no payment.

### `GET /payments/{id}`

`200` with the payment resource, or `404`.

### Payment resource

```json
{
  "id": "0b8e7f0e-3f7a-4d33-9a0e-0f6a2b1c9d10",
  "state": "COMPLETED",
  "payerAccountId": 12,
  "payeeAccountId": 34,
  "amount": "125.50",
  "currency": "ZAR",
  "reference": "invoice 1001",
  "rejectionReason": null,
  "createdAt": "2027-01-05T09:30:00Z",
  "correlationId": "order-4711"
}
```

Errors use RFC 9457 problem details (`application/problem+json`) with a stable `type` per error.

## Idempotency semantics

The behaviour follows the IETF HTTP API working group's Idempotency-Key header draft.

| Situation | Result |
|---|---|
| New key | Request is processed; the response is stored with the key |
| Same key, same request, original finished | The **stored** status and body are returned unchanged, with `Idempotent-Replayed: true`. No new payment, no ledger entry |
| Same key, same request, original still in progress | The duplicate **waits** for the original to commit (up to 2 seconds), then returns the stored response. If the wait times out → `409` with `Retry-After` |
| Same key, different request | `422`, nothing processed |

"Same request" means the same **fingerprint**: SHA-256 of a canonical form of the parsed request, not of the raw bytes, so whitespace or field order do not matter while any change in meaning does. The form holds the payer, payee, beneficiary bank, account and name, amount in minor units, currency and reference, in that order. Each is written as its length, a colon, its text and a semicolon (`3:ZAR;`), and an absent one as `-;`. The length says where a field ends, so text in a name or reference can never pass for the next field.

Until V14 the fields were joined with `|`, and text containing `|` could make two different requests look the same. A stored fingerprint cannot be recalculated, so each key records which form it was stored with (`fingerprint_version`), and a retry is compared in that form. Keys from before V14 therefore still replay. Such a request is also compared, in today's form, with the payment the key made, because the payment holds all the fields. Only an old key that made no payment is judged by the old form alone.

Keys are scoped to the endpoint (`POST /payments`). Keys are kept forever for now: there is no job that expires them.

## How it is implemented

Everything for one request happens in **one database transaction**:

1. `INSERT INTO idempotency_key … ON CONFLICT DO NOTHING` with `lock_timeout = 2s`. Running into it gives `409`. The later steps use the connection's own lock timeout, and running into that gives `503`.
   - If another transaction holds an uncommitted row for the same key, PostgreSQL makes this insert **wait** for it. This is how in-flight duplicates are serialised without polling.
   - If the insert returns no row, the key already exists: compare fingerprints and return the stored response (or `422`).
2. Insert the payment as `RECEIVED`, then call `Ledger.tryPost`.
3. Move the payment to `COMPLETED` (with its journal entry id) or `REJECTED` (with the reason), logging the transition.
4. Store the response status and body on the key row.
5. Commit.

Because the key, the payment, the ledger entry and the stored response commit atomically, there is no window in which a key exists without its result, or money moved without a key. If the process crashes before commit, nothing persists and the client's retry is processed as new; if it crashes after commit, the retry gets the stored response.

## Trade-offs

- Holding the key row lock for the whole request means a duplicate waits rather than failing fast. That is acceptable because on-us processing is short, and off-us processing only records the payment and an outbox event before returning `202`.
- Storing the full response body costs space but makes replays byte-for-byte identical, which is what clients need to reconcile.
