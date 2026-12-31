# ADR-0013: One deadline for a whole call to a bank, and one scheduler for each background job

- **Status:** Accepted
- **Date:** 2026-12-27
- **Implementation:** complete and covered by tests, see [Verification](#verification)

## Context

A bank that sent the headers of its answer and then went silent stopped all of Settle's background work. Retries, enquiries, settlement and reconciliation stood still until the connection closed, while the health check said `UP`. Two things had to come together:

- **The time limit did not cover the whole call.** The JDK's `HttpRequest.timeout` ends when the response headers arrive ([JDK-8208693](https://bugs.openjdk.org/browse/JDK-8208693)). `HttpClient.send` then waits for the body for as long as the connection stays open. The outbox lease and the clock margin both assume that a call has ended within `settle.switch.request-timeout`, so they rested on a limit that was not there.
- **All background jobs shared one thread.** With virtual threads on, Spring Boot schedules with a `SimpleAsyncTaskScheduler`, which runs every fixed-delay job on a single thread. The relay and the resolver wait for the calls they made, so one endless call held up every job.

## Decision

- **One deadline for the whole call**, from connecting to the last byte of the answer. `ParticipantClient` waits for the complete answer for `settle.switch.request-timeout`, then cancels the call, which closes its connection.
- **An incomplete answer is no answer.** It is recorded as `TIMEOUT` without a status, even if the headers said `202` or `404`. As before, a timeout only makes the outcome unknown. It never refunds ([ADR-0009](0009-refund-only-on-evidence.md)).
- **One scheduler, with one thread, for each job.** `BackgroundJobs` creates them and each `@Scheduled` names its own. An architecture test fails if a job names none or shares one. A job's own runs still never overlap.
- **A run that takes too long is shown, not killed.** `settle_job_running_seconds{job}` says how long the current run has taken, and `/actuator/health/jobs` answers `503` once a run exceeds `settle.jobs.overrun-after` (30 s). `/actuator/health` then says `DEGRADED` instead of `UP`, but still answers `200`: Settle takes payments, and a host that restarts it on an error status would also do so when reconciliation is catching up after an outage.

## Alternatives considered

- **Only the deadline.** It ends this freeze, but anything else that hangs one job, such as a database lock, would still stop the other three. The settlement test for this case fails with the deadline alone.
- **Only separate schedulers.** Settlement would go on, but the relay and the resolver would each still wait without end, and payments to healthy banks with them.
- **A body handler with its own timer.** It needs more code, and a timer that restarts with each byte would never stop a bank that sends one byte now and then.
- **Wait for a JDK that covers the body.** The change was made in December 2025, after JDK 25, the long-term release Settle uses. A deadline of its own also does not depend on the JDK's definition.
- **One shared pool with several threads.** Enough while the pool is at least as large as the number of jobs. Nothing would remind anyone to enlarge it for a fifth job.
- **Interrupt a run that takes too long.** Settling a large cycle may rightly take long, and stopping it would only make it start again. Calls to banks, the one thing known to hang, now end by themselves.
- **Report `DOWN`, or leave the overall status `UP`.** The first would cause the restarts described above. The second would tell operators that all is well while settlement stands still. A restart is safe, but it should be a person's decision or an explicit setting of the host.

## Consequences

- A call takes at most the request timeout, so the lease and the clock margin now rest on something that is enforced.
- A bank that is slow to send a long statement is cut off as well. `settle.switch.request-timeout` must allow for the largest statement, and the lease and margin follow it.
- If a bank's `202` is cut off after its headers, Settle does not count it as an acknowledgement. It sends the same message id again, which the bank recognises.
- One job can still delay itself: a relay or resolver run waits for its slowest call, now for at most the request timeout.
- Four mostly idle platform threads.
- **Not covered: jobs that fail quickly.** The health check notices a run that does not end. A job whose every run fails at once appears only in the log and in the backlog metrics.
- The deadline limits how long an answer may take, not how large it may be. A size limit was added on 2026-12-28: 64 KB for an answer, 10 MB for a statement (`settle.switch.max-answer-size`, `max-statement-size`). An answer over the limit is treated like an incomplete one and recorded as `TOO_LARGE`, without its status.
- **Not covered: the keep-awake ping** (`settle.switch.keep-awake-interval`, off by default). It has a scheduler of its own and moves no money, so the health check does not watch it. Its calls have the same deadline.

## Verification

| Part of the decision | Test |
|---|---|
| The deadline covers the whole answer: headers and then silence, and a bank that keeps sending slowly | `OffUsRoutingTest`, `UnknownOutcomeTest` |
| An incomplete answer has no status and never refunds | `OffUsRoutingTest`, `UnknownOutcomeTest` |
| The size limit applies in the same way | `AnswerSizeTest`, `OffUsRoutingTest`, `ReconciliationTest` |
| While any one job hangs, all others run | `BackgroundJobsTest`, `StalledBankTest` |
| A job never overlaps itself | `BackgroundJobsTest` |
| Every job names a scheduler, and none share one | `ArchitectureTest` |
| Overrunning jobs are shown and not stopped | `BackgroundJobsTest` |
