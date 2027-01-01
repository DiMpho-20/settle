# ADR-0024: The database tells the time

- **Status:** Accepted
- **Date:** 2027-01-01
- **Implementation:** `DatabaseClock` and `SettlementCycles`, covered by `DatabaseClockTest` and `CentralBankTest`

## Context

Several instances share one database ([ADR-0015](0015-several-instances-share-only-the-database.md)), and each used the clock of its own machine. Times decide about money: whether a cycle is over, whether an instruction has expired, who may claim an event next. Two machines whose clocks differ by a minute would decide differently about the same payment.

## Decision

**Every instance goes by the clock of the database.** It asks PostgreSQL for the time when it starts and every 30 seconds (`settle.clock.poll-interval`), and counts on by itself in between, with a timer that cannot jump. So reading the time costs no query.

- **Half of the time a question took is added to the answer.** An answer that took longer than half a second is not used, because counting on is more exact.
- **Without the database, Settle counts on.** It cannot move money then anyway.
- **A machine whose clock differs by more than two seconds gets a line in the log.** It does no harm any more, but logs and certificates still use it.

**A closed cycle settles the remaining doubt.** Small differences stay. If a payment clears by the time of an instance that is slightly behind, in a cycle that another instance has closed already, it takes the cut-off as its time and goes into the next cycle.

## Alternatives considered

- **Trust NTP.** It is right nearly always, and nothing would notice when it is not.
- **Use `now()` in every statement.** The decisions would be exact, but they are made in Java, where tests set the time, and each would need another query.
- **A lease for one instance that decides about time.** That brings the coordination back which ADR-0015 avoids.

## Consequences

- Two instances agree to within the time of a round trip to the database, usually milliseconds.
- If the database's own clock jumps, all instances follow it together at the next question. They still agree with each other.
- The time between Settle and other banks is another matter. For that there is the margin of five seconds after an expiry ([ADR-0009](0009-refund-only-on-evidence.md)).
