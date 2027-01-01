# Chaos testing

Phase 7 design: how Settle is tested against failures nobody planned. The planned ones are in [the testing strategy](../testing/strategy.md#required-failure-scenarios).

Two kinds of random test do different jobs:

| | `ChaosTest` | `PaymentLifecyclePropertyTest` |
|---|---|---|
| Runs | Two Settles on one database and the bank as separate processes, eight clients at once | One payment at a time inside the test |
| Finds | Problems that need real kills, real networks and real concurrency | Wrong decisions after an unusual order of events |
| A seed repeats | The requests and the order of faults, not how threads interleave | The whole run, step by step |
| Takes | A minute or more; every push (two short runs) and nightly (ten longer ones) | About 15 seconds for 100 payments, on every build |

## A chaos run

Eight clients make on-us and off-us payments without pause, and the bank's own customers send payments to Settle's. A client that gets no clear answer repeats its request with the same idempotency key until it does. Meanwhile a schedule drawn from the seed picks a fault about once a second:

- **Processes:** a Settle or the bank is killed with `kill -9`. A Settle is also restarted with a random [fault point](../testing/strategy.md#fault-injection-inside-settle) at which it halts by itself, so it dies exactly between two steps.
- **Network:** connections to the bank or to PostgreSQL are cut in mid-use, refused for a while, or slowed down. Answers from the bank stop after their headers and first byte, with the connection left open. (Added after the runs below: a seed now draws other faults than it did for them.)
- **The bank:** loses, holds or delays instructions, crashes before or after crediting, sends each report zero to three times or out of order, rejects payments, or stops answering enquiries.

All the while a settlement cycle closes every three seconds, is settled, and is compared with the bank's statement.

Then the faults stop. Settle has 60 seconds to finish, settle and reconcile everything (V1, V2, V3), and the records must agree:

1. The invariant checker finds nothing.
2. Every request a client made has exactly one payment, and it has a final outcome.
3. Every customer's balance equals the opening balance plus and minus their payments.
4. The bank credited each beneficiary exactly what Settle settled for them, and every payment the bank sent has the same outcome in both books. Settlement moved the difference between the two totals.
5. No reconciliation exception is open. The bank's statements are right here, so every difference must have been one of timing that a later cycle explained.

The last three matter most, because they compare Settle with records it does not control.

```bash
./mvnw -pl settle-core -am test -Pchaos                                  # one run, 30 seconds of faults
./mvnw -pl settle-core -am test -Pchaos -Dsettle.chaos.runs=10 -Dsettle.chaos.seconds=60
./mvnw -pl settle-core -am test -Pchaos -Dsettle.seed=1001               # the same requests and faults again
```

Results are added to `settle-core/target/chaos/summary.md`; each run's logs are next to it. The `Chaos` workflow runs every night and can be started by hand with a seed.

## Results

Eight runs with 60 seconds of faults each, on 2026-12-22 (4 virtual CPUs, two runs at a time). All eight ended with no violations and with both sides' books in agreement.

| Seed | Processes stopped | Network faults | Payments | Cleared | Refunded | Within Settle | Finished after |
|---|---|---|---|---|---|---|---|
| 1001 | 18 | 22 | 1289 | 89 | 836 | 364 | 18.1 s |
| 1002 | 5 | 29 | 2596 | 757 | 1051 | 788 | 20.0 s |
| 1003 | 13 | 26 | 888 | 74 | 564 | 250 | 15.4 s |
| 1004 | 12 | 22 | 765 | 52 | 474 | 239 | 11.4 s |
| 1005 | 15 | 23 | 229 | 111 | 51 | 67 | 7.5 s |
| 1006 | 12 | 26 | 736 | 155 | 369 | 212 | 11.3 s |
| 1007 | 15 | 25 | 997 | 106 | 593 | 298 | 15.1 s |
| 1008 | 15 | 25 | 1146 | 150 | 641 | 355 | 17.0 s |

In total Settle died 50 times (28 of them exactly between two steps) and the bank 55 times. Clients repeated 23,403 requests that got no clear answer. 5,098 instructions were sent more than once. "Finished after" counts from the last fault, including restarting both programs.

Most payments to the bank were refunded. That is expected here: instructions expire after 4 seconds in these runs, and the bank was often down for longer.

### With two instances

Since Sprint 12 every run has two Settles on one database. A client that gets no answer repeats its request at the other one, and one of them sometimes has to carry on alone. Two runs with 30 seconds of faults each, on 2026-12-31 on a machine with 4 virtual CPUs, one after the other. No violations.

| Seed | Payments | Settled | Refunded | Within Settle | Finished after |
|---|---|---|---|---|---|
| 1798740657914 | 829 | 154 | 429 | 246 | 15.3 s |
| 1798740657915 | 684 | 232 | 241 | 211 | 13.2 s |

### In both directions

Since Sprint 13 the bank sends payments as well. Two runs with 30 seconds of faults each, on 2026-12-31 on a machine with 4 virtual CPUs, one after the other: seeds 1798756061168 and 1798756061169. Clients made 765 payments and the bank sent 2,351. No violations, and both sides' books agreed about each one.

Building these runs uncovered a defect that no other test had shown: thousands of simultaneous requests, while the database was away, used up Settle's memory for good. It is fixed, and `FloodTest` repeats it ([limits](limits-explained.md#many-requests-at-once)).

### With settlement

Four runs with 60 seconds of faults each, on 2026-12-23 on the same kind of machine, two at a time. No violations.

| Seed | Payments | Settled | Refunded | Within Settle | Cycles paid | Differences explained later | Finished after |
|---|---|---|---|---|---|---|---|
| 4001 | 977 | 107 | 572 | 298 | 7 | 47 | 16.2 s |
| 4002 | 2016 | 264 | 1147 | 605 | 11 | 162 | 22.9 s |
| 4003 | 1107 | 158 | 599 | 350 | 6 | 112 | 15.3 s |
| 4004 | 1179 | 441 | 366 | 372 | 11 | 352 | 11.9 s |

"Differences explained later" are payments the bank had booked before Settle knew their outcome. They are frequent because a cycle lasts three seconds and Settle is often down for longer.

## Do the tests notice when something is wrong?

A test that never fails proves nothing, so rules were removed from Settle on purpose:

| Broken rule | `PaymentLifecyclePropertyTest` | `ChaosTest` |
|---|---|---|
| Refund when an enquiry times out | fails in all 10 repetitions | fails |
| Rely on sending right after commit; never look at the outbox again | fails in all 10 repetitions | fails |
| Refund on "never received" before the instruction expires | fails in all 10 repetitions | fails in some runs |

The third shows why both tests exist. It costs money only if an instruction is still on its way while the bank is asked, which a short chaos run may not hit. The step-by-step test hits it quickly.

## Checking a running system

The checks can also be run against any Settle database:

```bash
java -jar settle-core.jar --check-invariants --stuck-after=10m
```

It uses the application's database settings, only reads, and starts nothing else. It lists each check, with the offending rows if there are any. Exit code 0 means all passed, 1 that something was found, 2 that it could not run. With `--stuck-after` it also reports payments and messages unfinished for that long. A bank that is down causes those without any fault in Settle, so choose the limit accordingly.

With Compose: `docker compose exec settle-core java -jar /app/app.jar --check-invariants --stuck-after=10m`.

## Decisions

- **A small proxy in the test sources instead of Toxiproxy.** The processes run on the same machine and only need connections cut, refused or slowed. `FlakyLink` does that in about 150 lines, without a container that has to reach back to the host.
- **A seeded `Random` instead of jqwik.** jqwik 1.10 is built on JUnit Platform 1, and Spring Boot 4 brings JUnit 6. The cost is that a failing sequence is not shortened automatically; it is printed in full, and 20 steps are readable.
- **A bank that contradicts itself is left out.** If a bank says it paid and did not, no ledger can be right. Settle records the contradiction for a person ([failure-handling.md](failure-handling.md#what-operators-see)), which has its own tests.

## Limits

- The runs use one bank. Several at once are tested without random faults (`SeveralBanksTest`). PostgreSQL itself is never killed, only the connections to it.
- Clocks are not skewed, since everything runs on one machine.
- A green run shows that these faults, in this order, did no harm. It does not prove that none can.
