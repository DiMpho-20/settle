# Domain model

This document defines Settle's core concepts and how they relate. Where real-world practice varies between institutions or schemes, that is called out instead of presented as fact.

## Two separate records: lifecycle vs money

The most important distinction in Settle:

| | Payment lifecycle | Ledger |
|---|---|---|
| Answers | "Where is this payment in its journey?" | "Who owns how much money, and why?" |
| Shape | A state machine (`RECEIVED`, `ROUTED`, `UNKNOWN`, …) | Immutable, balanced journal entries |
| Mutable? | State advances, transitions are logged | Never. Append only |
| Can be uncertain? | Yes (`UNKNOWN` after a timeout) | No. Every entry is a committed fact |

A payment *causes* ledger entries at specific transitions, and each entry references the payment. But many lifecycle changes (`ROUTED`, `UNKNOWN`) move no money at all, and some ledger entries (settlement, funding) belong to no single payment. Treating the two as one leads to the classic bugs: balances that change when a status is "corrected", or money that moves twice because a status was retried.

## Money

- Amounts are **integers in minor units** (cents for ZAR), stored as `bigint`. Never floating point.
- Every amount carries a **currency** (ISO 4217 code). Every account has exactly one currency.
- A journal entry may only post to accounts of one currency until FX is introduced.
- Rounding rules become relevant only with FX or fees; they will be specified then.

## Double-entry accounting in Settle

Each **journal entry** is made of two or more **postings**. A posting is a signed amount against one account. Settle uses the convention *debit = positive, credit = negative*, so every entry's postings **sum to zero**.

Each account has a **normal side**. A customer deposit is a *liability* for the home institution (it owes the customer), so its normal balance is a credit. The customer-facing "available balance" is therefore the negated sum of postings. This sign handling lives in one place (the ledger) and is tested.

### Chart of accounts (initial)

| Account | Type | Normal side | Purpose |
|---|---|---|---|
| Customer account (one per customer account) | Liability | Credit | Money the home institution owes its customer |
| Payments in transit | Liability (suspense) | Credit | Funds taken from a customer for an off-us payment whose outcome is not yet final |
| Due to participant *X* (one per participant) | Liability | Credit | What the home institution owes participant *X* for cleared payments, until settlement |
| Due from participant *X* (one per participant) | Asset | Debit | What participant *X* owes for incoming payments, until settlement |
| Settlement account at the central bank (simulated) | Asset | Debit | The home institution's funds at the settlement bank |
| Funding / equity (simulation only) | Equity | Credit | Source of opening balances in test scenarios |

Real banks have far richer charts of accounts; this is the minimum that makes the flows below balance.

### Entries posted per flow

| Event | Debit (+) | Credit (−) |
|---|---|---|
| Off-us payment accepted | Customer account | Payments in transit |
| Beneficiary bank accepts (cleared) | Payments in transit | Due to participant *X* |
| Beneficiary bank rejects (reversal) | Payments in transit | Customer account |
| On-us transfer | Payer account | Payee account |
| Incoming payment from participant *X* | Due from participant *X* | Beneficiary customer account |
| Settlement of a cycle, one entry for all participants ([design](../design/settlement.md)) | Due to *X*; the settlement account if the banks owe more | Due from *X*; the settlement account if Settle owes more |
| Deposit of synthetic money (simulation only) | Settlement account | Funding / equity |

## Payment state machine

```mermaid
stateDiagram-v2
    [*] --> RECEIVED
    RECEIVED --> REJECTED: validation or insufficient funds
    RECEIVED --> ACCEPTED: funds moved to in-transit
    RECEIVED --> COMPLETED: on-us transfer posted
    ACCEPTED --> ROUTED: instruction delivered to participant
    ACCEPTED --> UNKNOWN: delivery outcome unknown
    ROUTED --> UNKNOWN: no final report before deadline
    UNKNOWN --> ROUTED: resend acknowledged, or enquiry shows still processing
    ROUTED --> CLEARED: participant accepted
    UNKNOWN --> CLEARED: enquiry shows accepted
    ROUTED --> REVERSED: participant rejected
    UNKNOWN --> REVERSED: enquiry shows rejected or not received
    CLEARED --> SETTLED: included in a settlement cycle
    REJECTED --> [*]
    REVERSED --> [*]
    COMPLETED --> [*]
    SETTLED --> [*]
```

Rules:

- Only the transitions shown are legal. Everything else is rejected and logged.
- `REJECTED`, `REVERSED`, `COMPLETED` and `SETTLED` are terminal.
- `UNKNOWN` is resolved only by **evidence** (a status report or an enquiry answer). "Not received" counts as a rejection only if asked after the instruction expired, from a bank that never showed it had it ([ADR-0009](../adr/0009-refund-only-on-evidence.md)). Once the instruction can no longer arrive, an operator may also decide, with their name and reason recorded ([design](../design/outbox.md#what-operators-can-do)).
- Money that goes back *after* a payment is final is a new payment in the opposite direction, linked to the original, never an edit to it. Settle can [return an incoming payment](../design/incoming-payments.md#sending-one-back) like that.

An [incoming payment](../design/incoming-payments.md#lifecycle) has a life of its own and a much shorter one: it is `CREDITED` or `REJECTED` in the transaction that receives it, and `CREDITED` becomes `SETTLED`. There is no unknown state on this side, because Settle is the one that decides.

## Entities

| Entity | Responsibility | Key relationships |
|---|---|---|
| **Customer** | A simulated person or business holding accounts. A concept, not a table: a customer account carries the name | Has many accounts |
| **Account** | A ledger account with one currency, a type and an overdraft floor; the code tells customer accounts (`CUST-`) from internal ones | Has many postings |
| **Ledger** | The whole set of accounts and journal entries; not a single table, but the module that owns them | Contains accounts, journal entries |
| **Journal entry** | One atomic, balanced financial event, with a type, a reference (e.g. payment id) and a timestamp. Immutable | Has ≥ 2 postings; may reference a payment, settlement or reversal |
| **Posting** (ledger entry line) | A signed amount against one account within one journal entry | Belongs to one journal entry and one account |
| **Account balance** (cache) | Current balance and version per account, updated in the same transaction as postings; always rebuildable from postings | One per account |
| **Payment** | The business request to move money from a payer account to a beneficiary, with its lifecycle state | Created via an idempotency key; has instructions, transitions, journal entries, at most one reversal |
| **Payment transition** | Audit row for each state change: from, to, cause, time | Belongs to a payment |
| **Payment instruction** | The interbank message (pacs.008-like) that the switch sends to the beneficiary's participant. Has a stable message id so the participant can deduplicate, and an expiry after which the participant must refuse it | Belongs to a payment; has attempts |
| **Payment attempt** | One delivery try of an instruction or enquiry, with its outcome (delivered, timeout, connection error, response code) and timing | Belongs to an instruction |
| **Payment switch** | The module that routes instructions to participants by beneficiary bank code. A component rather than a stored entity; its routing table is data | Uses participants |
| **Participant** (simulated bank) | An external institution reachable through the switch, with a bank code, endpoint, settlement accounts and a behaviour profile | Has a due-to account per currency, instructions, statements |
| **Idempotency key** | Client-supplied key with a fingerprint (hash of the canonical request), status (in progress, completed), stored response and expiry | Points to at most one payment |
| **Incoming payment** | A payment that another bank sent for a customer, with the bank's message id and reference, Settle's decision and the answer the bank got | Belongs to a participant; has one journal entry and a settlement cycle if credited; has a history |
| **Inbound message** | Every message received from a participant, recorded by its message id before processing; enables deduplication | May relate to a payment |
| **Outbox event** | A message to send, written in the same transaction as the state change that requires it. Tracks attempts, next retry time and dead-letter status | References its aggregate (e.g. payment) |
| **Settlement cycle** | The time from one cut-off to the next in one currency, with its status and the net position per participant. A payment joins its cycle when it clears | Has positions; one settlement journal entry |
| **Settlement position** | What went each way between Settle and one participant in one cycle, and the difference | Belongs to a cycle and a participant |
| **Participant statement** | A camt.053-like statement received from a participant for a cycle | Has statement lines |
| **Reconciliation item** | What became of one statement line or one payment: matched, or the kind of difference, with the rule that tied them and the reason | Links statement line and payment; anything but a match is an exception |
| **Reconciliation exception** | An item that is not a match, open until a person or a later match explains it. The resolution is a record of its own | Is a reconciliation item; has at most one resolution |
| **Reversal** | The explicit record that undoes a payment's earlier financial effect: reason, initiator and the compensating journal entry. The original entry is never touched | Belongs to one payment; references original and reversing journal entries |

## Entity relationships

```mermaid
erDiagram
    CUSTOMER ||--o{ ACCOUNT : holds
    ACCOUNT ||--|| ACCOUNT_BALANCE : "cached by"
    ACCOUNT ||--o{ POSTING : "posted to"
    JOURNAL_ENTRY ||--|{ POSTING : contains
    PAYMENT ||--o{ JOURNAL_ENTRY : causes
    PAYMENT ||--o{ PAYMENT_TRANSITION : "logs"
    PAYMENT ||--o| REVERSAL : "may have"
    REVERSAL ||--|| JOURNAL_ENTRY : "posts"
    IDEMPOTENCY_KEY |o--o| PAYMENT : creates
    PAYMENT ||--o{ PAYMENT_INSTRUCTION : "sent as"
    PAYMENT_INSTRUCTION ||--o{ PAYMENT_ATTEMPT : "delivered by"
    PARTICIPANT ||--o{ PAYMENT_INSTRUCTION : receives
    PARTICIPANT ||--o{ ACCOUNT : "has due-to and due-from"
    PARTICIPANT ||--o{ INBOUND_MESSAGE : sends
    PARTICIPANT ||--o{ INCOMING_PAYMENT : sends
    INCOMING_PAYMENT ||--o| JOURNAL_ENTRY : "credited by"
    INCOMING_PAYMENT }o--o| SETTLEMENT_CYCLE : "credited in"
    INCOMING_PAYMENT ||--o{ RECONCILIATION_ITEM : "judged in"
    PAYMENT ||--o{ OUTBOX_EVENT : emits
    SETTLEMENT_CYCLE ||--|{ SETTLEMENT_POSITION : has
    PARTICIPANT ||--o{ SETTLEMENT_POSITION : "owes / is owed"
    SETTLEMENT_CYCLE ||--o| JOURNAL_ENTRY : "settled by"
    PARTICIPANT ||--o{ PARTICIPANT_STATEMENT : issues
    PARTICIPANT_STATEMENT ||--|{ STATEMENT_LINE : contains
    PAYMENT }o--o| SETTLEMENT_CYCLE : "clears in"
    STATEMENT_LINE ||--|{ RECONCILIATION_ITEM : "judged in"
    PAYMENT ||--o{ RECONCILIATION_ITEM : "judged in"
    RECONCILIATION_ITEM ||--o| RESOLUTION : "closed by"
```

The physical schema of the ledger is in [Ledger schema](../design/ledger-schema.md). The columns, constraints and indexes of every table are in the migrations, in `settle-core/src/main/resources/db/migration`.

## Message formats

Settle uses JSON messages whose fields follow a small, recognisable subset of ISO 20022:

| Purpose | Inspired by | Direction |
|---|---|---|
| Customer credit transfer instruction | pacs.008 | Both |
| Payment status report | pacs.002 | Both |
| Payment status request (enquiry) | pacs.028 | Both |
| Statement | camt.053 | participant → Settle, when asked |

Field mappings are in the [off-us design](../design/off-us-payments.md#messages). A status enquiry is a plain `GET` by message id rather than a message of its own. Settle does not claim compliance with either ISO 20022 or ISO 8583.

## Glossary

- **Clearing**: exchanging and confirming payment instructions so each party knows what it owes. Here, the transition to `CLEARED`.
- **Settlement**: the actual transfer of funds between institutions that discharges those obligations.
- **Gross settlement**: each payment settled individually (e.g. real-time gross settlement systems). **Net settlement**: obligations are offset and only net amounts move at the end of a cycle. Settle implements deferred net settlement first.
- **Cut-off**: the time after which payments fall into the next settlement cycle.
- **Idempotency**: performing an operation more than once has the same effect as performing it once.
- **Transactional outbox**: writing outgoing messages to a table in the same transaction as the business change, then delivering them separately.
- **Saga / compensating action**: a multi-step process where each step commits locally and failures are undone by explicit compensating steps (here, reversals) rather than a distributed rollback.
