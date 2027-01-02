# Architecture decision records

Each ADR records one significant decision: its context, the decision, the alternatives considered and the consequences. ADRs are immutable once accepted; a changed decision gets a new ADR that supersedes the old one.

| ADR | Title | Status |
|---|---|---|
| [0001](0001-record-architecture-decisions.md) | Record architecture decisions | Accepted |
| [0002](0002-modular-monolith-with-separate-simulators.md) | Modular monolith with separate simulator processes | Accepted |
| [0003](0003-backend-language-and-framework.md) | Java and Spring Boot | Accepted |
| [0004](0004-postgresql-system-of-record.md) | PostgreSQL as the system of record | Accepted |
| [0005](0005-append-only-double-entry-ledger.md) | Append-only double-entry ledger in integer minor units | Accepted |
| [0006](0006-postgres-outbox-no-broker.md) | PostgreSQL outbox and work queue instead of a message broker | Accepted |
| [0007](0007-explicit-sql-over-orm.md) | Explicit SQL with Flyway instead of an ORM | Accepted |
| [0008](0008-concurrency-control-policy.md) | Concurrency control policy for ledger postings | Accepted |
| [0009](0009-refund-only-on-evidence.md) | Refund an unacknowledged payment only on evidence, using instruction expiry | Accepted |
| [0010](0010-operator-console-as-static-pages.md) | Operator console as static pages served by Settle | Accepted |
| [0011](0011-payments-join-their-settlement-cycle-when-they-clear.md) | Payments join their settlement cycle when they clear | Accepted |
| [0012](0012-trace-context-stored-with-the-payment.md) | The trace context is stored with the payment | Accepted |
| [0013](0013-one-deadline-per-bank-call-one-scheduler-per-job.md) | One deadline for a whole call to a bank, and one scheduler for each background job | Accepted |
| [0014](0014-every-wait-for-the-database-is-bounded.md) | Waits for the database are bounded, and one locked account cannot use every connection | Accepted |
| [0015](0015-several-instances-share-only-the-database.md) | Several instances share only the database | Accepted |
| [0016](0016-guest-access.md) | Guests see the console without names and can change nothing | Accepted |
| [0017](0017-several-banks-by-configuration.md) | Banks are configuration, and one bank's trouble stays its own | Accepted |
| [0018](0018-incoming-payments-decided-at-once.md) | An incoming payment is decided at once, and expiry makes silence safe | Accepted |
| [0019](0019-public-homepage.md) | The homepage is public, and its animation never touches the payment system | Proposed |
| [0020](0020-the-database-keeps-the-cached-balances.md) | The database keeps the cached balances | Accepted |
| [0021](0021-a-lab-run-breaks-one-payment.md) | A lab run breaks one payment, not a bank | Accepted |
| [0022](0022-a-return-is-a-payment.md) | A return is a payment | Accepted |
| [0023](0023-settled-when-the-central-bank-says-so.md) | A cycle is settled when the central bank says so | Accepted |
| [0024](0024-the-database-tells-the-time.md) | The database tells the time | Accepted |
| [0025](0025-guests-may-use-money-of-their-own.md) | Guests may use money of their own | Accepted |
| [0031](0031-customer-accounts.md) | Customers have accounts of their own, and their personal data stays out of the ledger | Accepted, extended by [0032](0032-customers-look-around.md) |
| [0032](0032-customers-look-around.md) | Customers look around like guests, and keep notes that can be forgotten | Accepted |

"Proposed" ADRs become "Accepted" once reviewed. The status is about the decision. A line "Implementation" says how far the code is. Template: Status, Date, Context, Decision, Alternatives considered, Consequences.
