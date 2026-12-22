# Off-us payments through the switch

Phase 4 design: a customer of the home institution pays a beneficiary held at another (simulated) participant bank. Concepts are in [DOMAIN_MODEL.md](../DOMAIN_MODEL.md); the API contract extends [payments-api.md](payments-api.md).

## Flow

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant API as Settle API
    participant P as Payments
    participant L as Ledger
    participant S as Switch
    participant B as Simulated bank

    C->>API: POST /payments (beneficiary bank code + account)
    Note over API,L: Transaction 1 (with the idempotency key)
    API->>P: RECEIVED → ACCEPTED
    P->>L: PAYMENT_ACCEPTED: debit payer, credit in-transit
    API-->>C: 202 Accepted (state ACCEPTED)
    Note over S: After commit
    S->>S: Transaction 2: store instruction (stable message id)
    S->>B: POST /instructions (pacs.008-like), attempt recorded
    B-->>S: 202 received
    S->>P: Transaction 3: ACCEPTED → ROUTED
    B->>B: Credit beneficiary (dedup by message id)
    B->>API: POST /participants/{code}/status-reports (pacs.002-like)
    Note over API,L: Transaction 4: inbound message recorded first
    API->>P: ROUTED → CLEARED
    P->>L: PAYMENT_CLEARED: debit in-transit, credit due-to participant
```

If the beneficiary bank rejects the payment (for example an unknown account), transaction 4 instead moves the payment `ROUTED → REVERSED` and posts `PAYMENT_REVERSED`: debit in-transit, credit payer. The original acceptance entry is untouched; a `reversal` row links the original and reversing entries with the reason.

## Entries per step

| Transition | Entry type | Debit | Credit |
|---|---|---|---|
| `RECEIVED → ACCEPTED` | `PAYMENT_ACCEPTED` | Payer (customer liability) | Payments in transit |
| `RECEIVED → REJECTED` | none | | |
| `ACCEPTED → ROUTED` | none | | |
| `ACCEPTED` or `ROUTED → UNKNOWN`, `UNKNOWN → ROUTED` | none | | |
| `ROUTED` or `UNKNOWN → CLEARED` | `PAYMENT_CLEARED` | Payments in transit | Due to participant *X* |
| `ROUTED` or `UNKNOWN → REVERSED` | `PAYMENT_REVERSED` | Payments in transit | Payer |

At most one entry of each type exists per payment, enforced by the unique index on `(entry_type, reference)` (P1). The invariant checker verifies that each payment's entries match its state (P4).

## Accounts

Created idempotently at start-up from configuration:

| Account | Code | Type |
|---|---|---|
| Payments in transit, per currency | `IN-TRANSIT-ZAR` | Liability |
| Due to participant, per participant and currency | `DUE-TO-SIMA-ZAR` | Liability |

## Messages

JSON, structured after a small subset of ISO 20022. Field names follow the ISO element names where practical. **This is not ISO 20022 compliance**: there is no XML, no business application header and only the fields Settle needs.

### Credit transfer instruction (inspired by pacs.008)

| Field | Meaning |
|---|---|
| `messageId` | Unique per instruction; the receiver deduplicates on it |
| `creationDateTime` | When Settle created the instruction |
| `endToEndId` | The payment id, carried unchanged end to end |
| `amount`, `currency` | Decimal string in major units and ISO 4217 code |
| `debtorName`, `debtorAccount`, `debtorAgent` | Payer and the home institution's bank code |
| `creditorName`, `creditorAccount`, `creditorAgent` | Beneficiary and their bank code |
| `remittanceInformation` | The payment reference |
| `expiryDateTime` | The receiver must reject the instruction if it first arrives at or after this instant. Settle's own addition ([failure handling](failure-handling.md)) |

### Payment status report (inspired by pacs.002)

| Field | Meaning |
|---|---|
| `messageId` | Unique per report; Settle deduplicates on it |
| `creationDateTime` | When the participant created the report |
| `originalMessageId`, `originalEndToEndId` | The instruction and payment it answers |
| `transactionStatus` | `ACSC` (accepted, settlement completed on the beneficiary side), `RJCT` (rejected) or `PDNG` (received, not decided) |
| `statusReason` | For `RJCT`: e.g. `AC01` (incorrect account number), `AM04` (insufficient funds), `TM01` (arrived after its expiry), `NARR` (other, see text) |
| `additionalInformation` | Free text |

Status and reason codes are taken from the ISO 20022 external code sets; real schemes use more of them and attach scheme-specific rules.

## Known gap until Phase 6

Transactions 1 and 2–3 are separate. If Settle crashes after transaction 1 commits but before the instruction is sent, the payment stays `ACCEPTED` with the payer's money in transit and nothing tells the beneficiary bank. Such a payment is listed as unresolved. Phase 6 closes the gap with a transactional outbox written in transaction 1.

A send that fails is a different case: the instruction is stored, so its outcome can be asked about. The payment moves to `UNKNOWN` and is resolved as described in [failure-handling.md](failure-handling.md). It is not resent.

## Ordering and duplicates

- The beneficiary bank may call back before Settle has recorded `ROUTED`. A status report for an `ACCEPTED` payment is evidence the instruction arrived, so Settle records `ACCEPTED → ROUTED → CLEARED` in one transaction; the switch's own `ACCEPTED → ROUTED` update then matches no row and does nothing.
- Every inbound report is inserted into `inbound_message` by `messageId` before it is applied. A duplicate hits the primary key and is acknowledged without effect (M2).
- A report for a payment that already has a final outcome changes nothing. It is recorded as `IGNORED`, or as `CONFLICT` if it contradicts that outcome.
- An interim `PDNG` report never moves a payment backwards from a final outcome, whatever order the reports arrive in.
