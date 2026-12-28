# Known gaps

Weaknesses that have been reproduced and are not fixed yet. Most have a test that describes the correct behaviour. Those tests have the tag `known-gap`, fail today, and are left out of `verify`:

```bash
./mvnw -pl settle-core -am test -Pknown-gaps
```

To close a gap, fix it, remove the tag from its test and delete its section here.

| Gap | Priority | Test |
|---|---|---|
| [One locked customer account can stop other payments](#one-locked-customer-account) | P1 | `LockContentionTest.aPaymentThatWaitsForItsPayerHoldsUpNoOtherPaymentToABank`, `LockContentionTest.aLockedCustomerAccountHoldsUpOnlyItsOwnPayments` |
| [A database that stops answering is waited for without end](#a-database-that-stops-answering) | P1 | None yet; reproduced by pausing PostgreSQL |
| [An entry can be extended after a restore](#an-entry-can-be-extended-after-a-restore) | P2, with R-21 | `LedgerRulesMigrationTest.aRestoredEntryStaysClosedToTheTransactionThatGetsItsNumber` |
| [NUL characters from banks](#nul-characters-from-banks) | P2 | `UnknownOutcomeTest.anAnswerWithNulInItsTextCountsAsUnreadable`, `UnknownOutcomeTest.anErrorPageWithNulIsStillRecorded`, `ReconciliationTest.aStatementWithNulInItsTextIsRefused` |
| [Vulnerable dependencies](#vulnerable-dependencies) | P1 | Not a matter for a test |

## One locked customer account

Every payment locks the balance rows of its accounts. If something else holds a customer's row, that customer's payments wait up to 2 s. Others suffer in two ways.

**One payment is enough to hold up all payments to other banks.** Rows are locked in ascending account id ([ADR-0008](../adr/0008-concurrency-control-policy.md)). The in-transit account is created with the first payment to a bank, so it has a lower id than every later customer. A payment to a bank from a locked customer therefore takes the in-transit row first and keeps it while it waits for the customer's. A refund to that customer does the same.

**About ten payments are enough to hold up everything.** Each one waiting keeps a connection, and the pool has ten. Measured with the row locked and clients that keep paying from that account:

| Clients | Other payments | Health check | Outbox relay |
|---|---|---|---|
| 8 | about 25 ms | `200` | about 2 ms |
| 10 | about 1.9 s | `200` after 1.9 s | about 1.8 s |
| 30 | over 4 s, or `503` | over 8 s, or `503` | over 4 s, or fails |

The timeouts keep this from lasting: it ends when the lock does, and no payment is lost or made twice. They do not prevent it.

**Proposed fix, in two parts:**

1. A payment to a bank, or a refund, first waits until the payer's row is free, without keeping it. Only then does it lock both rows in the usual order. Locking the in-transit row last would be simpler, but it moves the problem: a refund that waits for that row then holds up the customer's other payments. `LockContentionTest` showed this.
2. A second gate like `InTransitGate`, with at most three payments in progress for each customer account. They take turns at the row anyway.

In a trial of both, the two tests and the rest of the suite passed. Its effect on throughput has not been measured. Payments that share an account with the waiting ones, such as the same payee, still wait up to 2 s.

## A database that stops answering

PostgreSQL enforces the lock and statement timeouts. If the server freezes or the network drops its answers, nobody ends the wait. With PostgreSQL paused, requests were still waiting after 70 s, when the test stopped.

**Proposed fix:** the driver's `socketTimeout`, a little longer than the statement timeout. With 35 s, the same requests got `503` after 35 s.

## An entry can be extended after a restore

V15 closes an entry by comparing the number of the transaction that wrote it with the current one. A dump keeps the old numbers, and another server counts from its own. If an entry's number is still ahead there, one later transaction gets the same number and can add postings to the entry. This was reproduced with `pg_dump` and a second server. Settle itself never adds postings to an existing entry, so it takes a mistake in new code or by hand. The two postings must balance, so totals stay right, but history changes.

**Proposed fix:** a new migration that also compares the start time of the transaction with `created_at`. The restore procedure (R-21) then needs no special step.

## NUL characters from banks

PostgreSQL cannot store the character NUL. Status reports that contain it are refused with `400`. The other two ways in do not check:

| Message | What happens today |
|---|---|
| Status report | Refused with `400` |
| Answer to an enquiry | Saving it fails. The payment stays `UNKNOWN`, and the log is the only place that says why |
| Error page of a bank | The attempt is not recorded |
| Statement | Saving it fails at every interval, so that bank's later statements wait as well |

**Proposed fix:** read all three with the rules for status reports. An answer then counts as `INVALID_ANSWER` and a statement as unreadable. In error pages, which are only kept for people to read, NUL is replaced.

A refused statement still holds up the later ones. Showing it to operators is R-15.

## Vulnerable dependencies

No version in use has been checked against published vulnerabilities. Dependabot alerts will do that for the Maven dependencies in `pom.xml`, the GitHub Actions and the packages in `requirements.txt`. These need a separate check:

- the operating system packages and the Java runtime in the images `eclipse-temurin`, `postgres`, `grafana`, `prometheus`, `jaeger` and `k6`;
- the Swagger UI files packed inside the springdoc library;
- the project's own code, its configuration and its secrets.
