# ADR-0015: Several instances share only the database

- **Status:** Accepted
- **Date:** 2026-12-31
- **Implementation:** complete and covered by tests, see [Verification](#verification)

## Context

With one instance, every deployment and every crash is an outage. A second one was never tried, although ADR-0006 and ADR-0008 were made with it in mind: work is claimed with row locks, and rules are constraints. What a process keeps in memory is easy to overlook, and then a payment is correct only as long as the same process sees all of its requests.

An inventory found one thing that broke with two instances: who has signed in was kept in memory, so an operator was signed out whenever a request reached the other instance.

## Decision

**Instances share the database and nothing else.** They do not know of each other, there is no leader, and any request can go to any of them.

- **Sessions are in PostgreSQL** (Spring Session JDBC, V22). A login or a logout counts everywhere at once.
- **Every instance runs every background job.** A job claims its work in the database, so instances divide it and never repeat it:

| Work | What keeps two instances apart |
|---|---|
| The same request sent to both | Unique idempotency key. The second waits for the first and returns its answer |
| Two payments from one account | Row lock on the balance, taken in a fixed order |
| Sending an instruction | `FOR UPDATE SKIP LOCKED` and a lease with an attempt number, so a slow instance cannot finish what another took over |
| Asking a bank for an outcome | The same: a claimed row and a lease |
| A bank's report arriving twice | Unique message id for each bank |
| Settling a cycle | Exclusive lock on the cycle, and a unique index on its entry |
| Reading a bank's statement | Both may fetch it. It is stored once, by a unique index |
| Writing an instruction while an operator refunds the payment | A trigger that takes turns with the refund at the payment's row (V22) |
| Starting at the same time | Flyway's own lock, so migrations run once |

- **What stays in memory protects an instance, not the money:** the limits of [ADR-0014](0014-every-wait-for-the-database-is-bounded.md) belong to each instance's own connection pool. The count of failed logins is kept by each instance too, so with two instances somebody can guess twice as often.
- **A load balancer may send a request to another instance only if the first one did not take the connection.** Whether a request that was cut off did its work is for the client to find out, by repeating it with the same key.

## Alternatives considered

- **Sticky sessions.** The load balancer sends a browser to the same instance each time. No table is needed, but everybody at an instance is signed out when it stops, which is the moment a second one is for.
- **Sessions in a signed token.** Nothing to store. A logout then cannot take effect before the token expires, unless the revoked ones are stored after all.
- **Redis for sessions and limits.** One more server that has to be run, secured and backed up, for a few rows. PostgreSQL is already there, and Settle cannot work without it anyway.
- **One leader that runs the background jobs.** It needs an election and a time during which nobody leads. Since the claims are needed anyway, in case a leader was only slow and not dead, the election would add nothing.
- **Counting failed logins in the database.** It would close the gap of the per-instance count, and give a stranger a way to make Settle write to the database. The longest pause, a minute, makes twice as many guesses harmless against a password of at least 12 characters.

## Consequences

- An instance can be stopped or killed at any moment. Its unfinished work is taken over when the lease ends.
- PostgreSQL is still one server. If it stops, all instances stop taking payments. They recover when it is back.
- More instances do not make one busy account faster, because the row lock is the limit ([load testing](../design/load-testing.md)). They help where the work of the application itself is the limit.
- Each instance brings its own pool of ten connections, and PostgreSQL allows 100 by default.
- During an upgrade, old and new instances run on the new schema at once. Migrations have to allow that. So far they were written for a restart, and an upgrade without an interruption has not been tested.
- Every instance reports the same backlog, read from the database, so dashboards take the maximum and not the sum.

## Verification

| Part of the decision | Test |
|---|---|
| One key sent to both at once makes one payment, and all get the same answer | `TwoInstancesTest` |
| The same money cannot be spent at each | `TwoInstancesTest` |
| Each instruction is sent once, and the bank credits each payment once | `TwoInstancesTest` |
| One is killed in the middle: every request is answered, every payment settles once | `TwoInstancesTest` |
| Both start on an empty database at the same time | `TwoInstancesTest` |
| A login and a logout count at both | `SharedSessionTest` |
| Random faults with two instances, bank, network and database failing | `ChaosTest` ([results](../design/chaos-testing.md#results)) |
| No instruction for a payment that was refunded | `DeliveryRetryTest` |
