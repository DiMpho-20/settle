# Customer accounts

Anybody can sign up where Settle runs with a login, and gets a practice account with R1,000 in pretend money. Why it is built this way is in [ADR-0031](../adr/0031-customer-accounts.md) and [ADR-0032](../adr/0032-customers-look-around.md).

## Signing up

`/home/sign-up.html` asks for a first name, an email and a password of at least 12 characters.

![The sign-up page while it is being filled in: the name is on the card and the plant has grown](images/sign-up.jpg)

The plant grows with the form. It uses how long the entries are, and only the first name is shown, on the card. It blooms when Settle has answered that the account is open, and not before.

![After Settle has opened the account](images/sign-up-done.jpg)

The page then logs in with what was typed, and **Go to my account** leads on. If that does not work, because the email was known with another password or the connection dropped, it asks for a login instead.

Settle answers a known email exactly like a new one, and changes nothing. A page that said "this email is taken" would tell anybody who asks whether a person has an account.

## Logging in

Customers and the operator use the same page. An operator lands on the desk, a customer on their own page.

![The login page](images/login.jpg)

## A customer's own page

![A customer's page with the balance, the form to send money, and the payments](images/customer-account.jpg)

- **Send money** to another customer by account number, which arrives at once, or to an account at a simulated bank. B-100, B-200 and B-300 exist there. Any other number comes back.
- **Check the payment** shows who gets how much before anything is sent. An optional note, such as "Rent", stays with the sender.
- **What came and went** says what each payment's state means: "On its way", "Waiting", "Arrived" or "Came back". It can be filtered and searched by account number or note. It looks again every two seconds while a payment is on its way, and not at all while the page is hidden.
- **A payment opens** with everything that happened to it, in plain words, and with its entries in the ledger.

![One payment with its history and its ledger entries](images/customer-payment.jpg)

- **Statement** lists every movement with the balance after it, for any period. It comes from the ledger and not from the list of payments, so a payment that came back has two lines.

![The statement with the balance after each movement](images/customer-statement.jpg)

- **Profile** shows the name, the email and the account number. The password can be changed there, which ends the other sessions.
- **Explore Settle** opens the console, with the rights of a [guest](../operations/access.md).
- **If the connection drops** while a payment is sent, the page asks to press Send again. It sends the same idempotency key, so the payment is made once.
- **Delete my account** asks for the password. Name, email, notes and password are deleted, the rest of the money goes back, and the account is closed. It is refused while a payment is on its way.

## Where the data is

All in Settle's PostgreSQL database: the table `customer` holds the name, the email and a bcrypt hash of the password. The password itself is not stored anywhere. Notes are in `customer_payment_note`, and go with the customer. Online that database is Neon; on your own computer it is the container `postgres`.

```sql
SELECT first_name, email, password_hash, account_code FROM customer;
```

## Limits

| What | Most | Setting |
|---|---|---|
| Sign-ups from one address in an hour | 5 | `settle.sign-up.per-hour-and-address` |
| Sign-ups in a day | 200 | `settle.sign-up.per-day` |
| One customer's payments in a day | 100 | `settle.sign-up.payments-per-day` |

The first is counted in the memory of each instance, so a restart forgets it.

- A forgotten password cannot be reset, because Settle sends no emails.
- An email is not checked. Somebody can sign up with one that is not theirs, and gets nothing of that person's.
