# ADR-0020: The database keeps the cached balances

- **Status:** Accepted
- **Date:** 2027-01-01
- **Implementation:** V24, covered by `BalanceProtectionTest`

## Context

The cached balance of an account decides whether a payment is covered. Until now the ledger API updated it after inserting the postings, so the application's database role had the right to write any balance at any time. The invariant checker would notice a wrong one (L4), but only afterwards.

The first design rejected a trigger, because it locks balance rows in the order of the postings. Two transfers in opposite directions could then deadlock.

## Decision

**A trigger on `posting` adds each posting to its account's balance, and the application's role loses the right to write balances.**

- The ledger API still locks the balance rows first, in ascending order of account, and still checks the floor under those locks. When the trigger runs, its locks are already held, so the reason against it no longer applies.
- The trigger function runs with the rights of the schema's owner. The application's role cannot call it.
- A second trigger refuses a changed balance that does not come from a posting, also for the owner, like the rules about ledger history.
- The role keeps the right to set an account's floor, which happens when an account is opened.

## Alternatives considered

- **Keep the application's update and check it at commit.** A deferred trigger could compare the change of a balance with the postings of the same transaction. It needs the balance from before the transaction, stored somewhere, and runs a query for each account. It is more code for a weaker rule.
- **Calculate balances from postings when they are needed.** Nothing could be wrong then, but the check before each payment would read the whole history of the account.
- **Leave it to the invariant checker.** It finds a wrong balance after payments have been accepted on the strength of it.

## Consequences

- L4 holds by construction for everything that can write to the database, also for a repair by hand.
- A transfer needs two statements fewer.
- The experiments that show lost updates have to switch the trigger off first, because the mistake they demonstrate is no longer possible.
