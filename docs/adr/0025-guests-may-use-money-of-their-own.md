# ADR-0025: Guests may use money of their own

- **Status:** Accepted. It replaces the rule in [ADR-0016](0016-guest-access.md) that guests can change nothing
- **Date:** 2027-01-01
- **Implementation:** `GuestAccounts`, `WebSecurity` and `RequestLimitFilter`, covered by `GuestAccessTest` and `RequestLimitTest`

## Context

Somebody who opens the demonstration wants to see a payment fail and recover. A guest could only look at what others had done, and the page that shows it, the failure lab, waited for an operator. On the other hand, one visitor must not be able to spoil the demonstration for the next, or to use up a small free server.

## Decision

**A guest may open demo accounts, put synthetic money on them, pay from them and run the failure lab.**

- **Only from accounts that this guest opened.** They are remembered in the guest's session. For every other account the answer is the same as for one that does not exist.
- **With limits:** ten accounts for each session, R10,000 for each deposit, no overdraft.
- **Nothing that others notice.** A guest cannot stop a bank, change how a bank or the central bank behaves, decide about a payment, return one or close a difference.
- **Names stay hidden**, except those of the guest's own accounts. A search for an account or a reference finds only the guest's own payments, because a hit would say something about somebody else.

**Every address has a limit for requests**, whoever is signed in: reading, changing, and the two requests that read whole tables each have their own ([limits](../operations/access.md#limits-for-each-address)). Above it the answer is `429` with `Retry-After`. Banks are not limited, because they have a token and a payment of theirs must not wait behind visitors.

**The operator stays one shared login, and dual approval is not built.** Two people who approve each other's decisions need two identities. With one login in the configuration, a second approval would only look like one. What exists instead is that every decision needs a reason and is stored for ever.

## Alternatives considered

- **A copy of the data for each visitor.** Complete isolation, and far too much for a demonstration.
- **Limits in front of Settle.** The host offers none that can be configured on the free plan, and the limit for whole-table checks needs to know the application.
- **Several operators with roles.** Worth it for a real console, where it would come from the company's single sign-on.

## Consequences

- Accounts of guests stay in the ledger, which never forgets. At most 100 guests at a time with ten accounts each, and the limits for each address, bound how fast that grows.
- The limits are kept in memory. A restart forgets them, and each instance counts for itself, so two instances allow twice as much.
- People behind one address, such as an office, share its limits.
