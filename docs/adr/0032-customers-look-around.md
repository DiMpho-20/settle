# ADR-0032: Customers look around like guests, and keep notes that can be forgotten

- **Status:** Accepted
- **Date:** 2027-01-02
- **Implementation:** done, with migration V36

## Context

[ADR-0031](0031-customer-accounts.md) gave people who sign up one page of their own and nothing else. Three things about it did not hold up:

- **Somebody who signed up could see less than somebody who did not.** A guest opens the failure lab, the payments and the settlement. A customer was sent back to their own page and had to log out to look at the rest.
- **Sign-up ended with a second form.** Settle had opened the account and then asked for the same email and password again.
- **A payment had no reference.** ADR-0031 left it out because words can be about a person, while payments can never be edited. But without a word such as "Rent", a list of payments is hard to read.

A password could not be changed either, so somebody who had told it to another person could only delete the account.

## Decision

### The console is open to customers where guests are let in

A customer may send exactly the requests that a guest may, and gets the same answers with the same things left out. They are two lists in `WebSecurity` that both roles are in, so that they cannot drift apart. Where guests are not let in, a customer still has their own page only.

In the console a customer is nobody in particular. Their own account is not in its list of accounts, and they open demo accounts to try things, as a guest does. Their own money stays on their own page. This keeps one rule: a request about a customer's own account always takes the account from the login and never from a number in the request.

### Logged in right after sign-up

The page logs in with the email and password that were just typed, through the same login as everybody, so that a new session, the slow password check and the limit on failures apply. If that does not work, the page asks the customer to log in and says: "Signed up before? Use the password you chose then."

This reveals no more than before. Anybody could already sign up with an address and then try the password, as ADR-0031 says. The server still answers a known address like a new one.

### A note for oneself, stored apart

A customer can write up to 140 characters beside a payment. The note is in a table of its own, `customer_payment_note`, and not on the payment. Deleting the customer deletes the notes in the same transaction. Nobody else sees them: not the bank, not the customer who is paid, and not an operator.

It is part of the request that an `Idempotency-Key` stands for. The same key with another note is another request and is refused. Of the note itself only a hash is kept with the key.

### A new password

It asks for the old one, and a wrong answer counts as a failed login. Every other session of the customer ends. The database lets the application change this one column of `customer` and no other.

### The description of the API is public

The repository is public, so the list of requests is no secret, and a closed Swagger page only kept readers out. Reading it needs no login now. Sending a request from it still does.

## Alternatives considered

- **Show the customer's own account in the console.** One place for everything, but the console takes account numbers from the request, so each of its endpoints would need to ask whose it is. A mistake in one of them would show somebody's money.
- **Send the note to the other side as a reference.** That is how banks do it. It would put free text about people into payments, messages and the other bank's journal, where nobody can delete it.
- **Encrypt the reference and throw away the key.** It can be forgotten without deleting a row, but needs a key for each customer and somewhere to keep them. A table does the same here.
- **Let the sign-up request answer with a session.** One request less. It would be a second way to log in, with its own copy of the rules.

## Consequences

- A customer can open ten demo accounts in each session, as a guest can. The limits for each address stand in front of both.
- The receiver does not learn what a payment is for.
- A forgotten password still cannot be reset, because Settle sends no emails.

## Verification

| Part of the decision | Test |
|---|---|
| A customer may do what a guest may and nothing more, by going through all endpoints as both | `CustomerAccountsTest.aCustomerHasTheirOwnAccountAndWhatEveryGuestHasAndNothingElse` |
| The console tells a customer nothing about others | `CustomerAccountsTest.theConsoleTellsACustomerNothingAboutOthers` |
| Without guests there is no console for customers | `SignUpLimitsTest.withoutGuestsACustomerDoesNotSeeTheConsole` |
| The note is in one column, is part of the request, and goes with the customer | `CustomerAccountsTest.aNoteBelongsToTheRequestAndCanBeForgotten` |
| A new password ends the other sessions | `CustomerAccountsTest.aNewPasswordReplacesTheOldOneAndEndsTheOtherSessions` |
| Somebody else's payment is as if it did not exist | `CustomerAccountsTest.onesOwnPaymentsCanBeFoundAndReadInFull` |
| Sign-up leads to the account, and asks for a login if it cannot | `CustomerBrowserTest.thePlantBloomsOnlyWhenSettleHasOpenedTheAccount`, `whoSignedUpBeforeIsAskedToLogIn` |
| The API's description is public and nothing else became so | `OperatorLoginTest.everyoneMayReadTheDescriptionOfTheApi`, `theHomepageNeedsNoLoginAndNothingElseBecamePublic` |
