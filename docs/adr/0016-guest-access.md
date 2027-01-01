# ADR-0016: Guests see the console without names and can change nothing

- **Status:** Accepted, and changed in two points: guests may run the failure lab ([ADR-0021](0021-a-lab-run-breaks-one-payment.md)), and they may use demo accounts of their own ([ADR-0025](0025-guests-may-use-money-of-their-own.md)). What it says about reading, names and sessions still holds
- **Date:** 2026-12-31
- **Implementation:** complete and covered by tests, see [Verification](#verification)

## Context

Settle can run online, behind the operator's login. Showing it to somebody then means giving away the operator's password, and with it the right to refund payments and to make the simulated bank fail.

## Decision

**A visitor can get a session as a guest, if the deployment allows it** (`SETTLE_GUEST_ENABLED`, off by default, and without meaning while no login is required).

- **A guest is not an account.** There is no user, password or stored data for it, only a session with the role `GUEST` and the name `guest`. The operator cannot have that name while guests are let in.
- **A list says what a guest may read; everything else is the operator's.** The list holds `GET` requests only: the three pages, and what they load. It has no accounts, payments API, simulation, API description, metrics or repairs. A new endpoint is closed to guests until somebody adds it to the list.
- **People are left out of the answers by the server.** A guest sees amounts, states, times, banks and Settle's own accounts. It does not see customers' names or account numbers, operators' names and reasons, or anything another bank wrote. Free text is left out whole, because a name inside it cannot be recognised with certainty.
- **The session is short and always new.** It ends after 15 minutes without a request. Entering needs the CSRF token, and never continues a session that already existed. If a guest signs in as the operator, that is a new session again, with nothing carried over.
- **There can be 100 guests at once**, at all instances together. Then the answer is `429`. The operator can always sign in.
- **The console offers a guest no actions.** That is only for clarity. What protects Settle is that the server refuses them.

## Alternatives considered

- **A second account called "demo" with a published password.** It looks like an account, can be mistaken for one, and its password would be sent around and reused.
- **No login for reading.** Then everyone sees customers' names, and nothing tells a visitor from an operator whose session ended.
- **A separate copy of the data for each guest.** A guest could then try payments and the failure lab. It needs a database for each visitor and a way to clean up, which is much for a demonstration. Running Settle locally gives the same in two commands.
- **Letting guests run the failure lab.** At the time, a run changed how the simulated bank treated every payment, so one visitor could spoil what another one sees. Since ADR-0021 it affects only its own payment, and guests may run it.
- **Hiding fields by their name in the finished JSON.** A new field would be shown until somebody notices. `GuestView` builds each answer from its parts, so a new part of a record does not compile until somebody decides about it.

## Consequences

- What a guest sees are real records of this Settle. The masking matters even though all customers are synthetic, because the design should hold if they were not.
- Payment ids are shown. They are random, and with one a guest can read only the same masked history.
- A page that stays open keeps the session alive, since it asks for news every two seconds.
- A guest's reading costs the same as an operator's. Since ADR-0025 there is a limit for each address.

## Verification

| Part of the decision | Test |
|---|---|
| Every endpoint of the application is tried, and only those on a second list, written in the test, are allowed | `GuestAccessTest` |
| Names, account numbers, reasons and banks' texts are in the operator's answers and not in the guest's | `GuestAccessTest` |
| CSRF token, new session, short session, change to operator, limit | `GuestAccessTest` |
| Off without the setting or without a login; the reserved name | `GuestsNotLetInTest` |
| The console as a guest sees it, and signing in from there | `ConsoleBrowserTest` |
| Removing the role check or the masking makes a test fail | `scripts/check-safeguards.py` |
