# ADR-0031: Customers have accounts of their own, and their personal data stays out of the ledger

- **Status:** Proposed
- **Date:** 2027-01-01
- **Implementation:** not started

The number is provisional and will be settled before this is merged.

## Context

Settle has one login, the operator's. Somebody who opens the homepage cannot do anything of their own: the console is for the bank's staff, and a guest may only look.

People should be able to sign up, get pretend money and make a payment. That brings in three things Settle has not had: passwords of strangers, personal data, and callers who must see one account and no other. The ledger can never be edited, while a person may ask to be forgotten.

## Decision

### What a new person goes through

1. **Sign up** on the homepage: first name, email, password.
2. The server answers, the plant blooms, and the page shows **Log in**.
3. After the login, the customer's own page opens: the balance (R1,000 at first), a form to send money, and the list of their payments with the state of each.

An operator logs in on the same page with the user name from the deployment's settings and still lands on the desk. The field will be called "Email or user name". Nobody can take the operator's name, because a customer's name is always an email address.

### Who may do what

- **A new role, `CUSTOMER`, may call `/me/**` and nothing else.** The rule that everything unlisted is for the operator stays as it is, so the console, other customers' data, repairs, `/sim/**`, the failure controls and every future endpoint are closed to customers by themselves.
- **The account always comes from the login.** No request of a customer names a paying account, so there is none to replace with somebody else's.
- **A customer's payment goes through the existing payment service,** with its idempotency key, state machine and limits. There is no second way to move money.

### What is stored

One new table, `customer`, in the same PostgreSQL database as everything else. Online that is Neon; on a developer's computer it is the local database.

| Column | Content |
|---|---|
| `id` | Random UUID |
| `first_name` | 1 to 24 characters |
| `email` | As typed. A unique index on `lower(email)` makes `Ann@x.za` and `ann@x.za` one person |
| `password_hash` | bcrypt, by the encoder that already protects the operator's password. **The password itself is never stored or logged** |
| `account_id` | The customer's ledger account |
| `created_at` | When they signed up |

Passwords have at least 12 characters and at most 72 bytes, because bcrypt looks at no more than that. There are no rules about digits or symbols.

The ledger account is named only by its code. **The name and email are in `customer` and nowhere else,** and a customer's payment carries no free text.

### R1,000, exactly once

One transaction inserts the customer, opens the account and posts a balanced entry: debit "Simulation funding", credit the customer. Either all three exist or none.

If the form is sent twice, even at the same moment, the unique email lets one insert through. The other finds the address taken and stops before it opens an account or posts anything. A unique index on the reference of opening entries is a second safeguard in the database.

### Not telling strangers who has an account

- Signing up with a known address gets the same answer as with a new one, and takes as long, because the password is hashed either way. Nothing about the existing account changes.
- Therefore the page cannot say that the address is taken. Beside "Log in" it says: "Signed up before? Use the password you chose then."
- **This does not close the gap completely.** Somebody can sign up with an address and then try to log in with the password they just chose. If it fails, the address was already known. Only a confirmation email closes this, and Settle has no way to send one yet.

Sign-ups are limited to 5 an hour from one address and 200 a day in total, which also protects the free database. Failed logins are slowed down as they are today.

### Deleting an account

"Delete my account" asks for the password. One transaction returns the remaining pretend money with a balanced entry, deletes the `customer` row, and ends every session of that customer. It waits until no payment is on its way.

The ledger keeps its entries, since history cannot be edited. They belong to an account with a code and no name, and nothing connects it to a person any more. Backups made earlier still hold the row until they are deleted.

### On a developer's computer

`docker compose up` has no login, so there is nobody to be. An extra file, `compose.login.yaml`, starts Settle with the login on. The existing demos keep working without it.

### Google later

A table `customer_identity` (provider, the provider's id for the person, customer) and an optional password. Spring Security's OAuth client does the protocol. Somebody who arrives from Google with an address that already has a password is asked for that password once before the two are joined. Otherwise, whoever signed up first with someone else's address would share their account.

## Alternatives considered

- **Sign-up that only opens the console as a guest.** Quicker, but there is no reason to sign up for it.
- **An outside login service** (Auth0, Firebase). It stores no passwords here, but it is a second system that holds the personal data, and the one transaction around customer and money would be lost.
- **The name on the ledger account, as for simulated customers.** The application cannot change or delete it there, so a person could never be forgotten.
- **Saying "this email is already registered".** Friendlier, and common. It tells anybody who asks whether a person has an account.
- **Sending a confirmation email now.** The right end state. It needs a mail provider, a domain and a secret, so it is a step of its own.

## Consequences

- **A forgotten password cannot be reset** until Settle can send email. The customer has to sign up again with another address. The sign-up page says so.
- An address is not checked, so somebody can sign up with one that is not theirs. They get pretend money and nothing of that person's.
- Settle then holds personal data. It is little, in one table, and never shown to guests. An operator sees account codes, not names.
- Customers' payments appear on the desk like all others, and count in every invariant.

## Verification

| Part of the decision | Test to write |
|---|---|
| A customer is refused on every endpoint except `/me/**`, by going through all of them | Like `GuestAccessTest` |
| One customer cannot see or spend another's money | Two customers, every `/me` endpoint |
| The form sent twice, one after the other and 20 times at once: one customer, one R1,000 entry | Concurrency test |
| The answers for a known and a new address are the same | API test |
| No password in the log, the database or an answer | API test |
| After deletion no name or email is left in any table, and the ledger still balances | Searches every text column |
| All ledger invariants hold after each of these | The existing checker, which runs after every integration test |
