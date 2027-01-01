# ADR-0017: Banks are configuration, and one bank's trouble stays its own

- **Status:** Accepted
- **Date:** 2026-12-31
- **Implementation:** complete and covered by tests, see [Verification](#verification)

## Context

The switch has routed by bank code from the start, but only one simulated bank was ever run. Three things were hidden by that:

- All banks shared one secret, so any bank could have reported the outcome of another bank's payments.
- Work was claimed oldest first, whoever it was for. A bank that is down collects the oldest work, so its retries would have filled every batch while payments to healthy banks waited.
- Statements were fetched one bank after another. A bank that answers slowly would have delayed the comparison of all others.

## Decision

**A bank is an entry in the configuration:** code, name, address and, if it has one, its own secret. No code knows a bank by name. A bank without an address is not used.

- **Each bank can have its own secret.** It is checked against the bank named in the address of the request. A bank with its own secret is not let in with the common one. The common one remains for banks that have none of their own.
- **Each bank gets a share of every batch.** The outbox and the resolver take up to a fixed number of items *for each bank*, so a queue at one leaves the others' work untouched.
- **Statements are fetched from all banks at the same time,** each on its own virtual thread and each with the usual deadline. Within one bank the order stays the oldest missing statement first.
- **The simulator is one program with profiles.** `SIM_PROFILE` says what a bank is usually like: reliable, slow, rejecting or unavailable. Every fault of the failure lab can be set for each bank on top of that. Compose runs Bank A (reliable) and Bank B (slow), each with its own books.

## Alternatives considered

- **A table of banks that operators can edit.** Banks could then join without a restart. It needs screens, permissions and an audit of its own, and secrets would be in the database. Joining a payment system is rare and deliberate, so a restart is no burden.
- **One queue and one worker for each bank.** That separates them completely, but the number of threads then grows with the number of banks, and [ADR-0013](0013-one-deadline-per-bank-call-one-scheduler-per-job.md) ties health checks to a fixed list of jobs. A share of each batch gives the same protection with one SQL query.
- **A circuit breaker** that stops calling a bank after several failures. Growing pauses between retries and the share of each batch already limit what a broken bank costs. A breaker adds a state that can be wrong.
- **A different program for each kind of bank.** The differences are in behaviour and not in the messages, so it would be the same code several times.

## Consequences

- Adding a bank means one entry in `application.yaml` and its two variables. Its accounts are opened at the next start.
- A run of the outbox still takes as long as its slowest call, at most the request timeout of 2 seconds. A stalled bank can delay the next run by that much, but no longer keeps others' work from being picked.
- With many banks a batch grows with their number. That suits a handful. Hundreds would need a limit in total as well.
- A shared secret proves which bank is calling only as long as it stays secret. Real banks use certificates and signed messages.

## Verification

| Part of the decision | Test |
|---|---|
| Payments to a reliable, a rejecting and an unavailable bank at once take the course of their own bank | `SeveralBanksTest` |
| A bank cannot report for another | `SeveralBanksTest`, `ParticipantTokenTest`, `scripts/check-safeguards.py` |
| A long queue at one bank does not hold up another's payments and enquiries | `EveryBankGetsItsTurnTest` |
| A bank that does not send its statement does not delay another's | `ReconciliationTest` |
| The profiles | `BankProfileTest` |
