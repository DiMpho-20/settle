# Access, guests and limits

Who may do what where Settle requires a login, and how much one visitor may ask of it. The login is off for local runs and on for the [deployment](../deployment.md).

## Who may do what

| | Anybody | Guest | Customer | Operator |
|---|---|---|---|---|
| Homepage, login, sign-up, health check, description of the API | Yes | Yes | Yes | Yes |
| Own account, statement, profile and password under `/me` | | | Yes | |
| See the overview, the banks, the desk, payments, settlement and incoming payments | | Without names | Without names | Yes |
| See accounts and their statements | | Own demo accounts | Own demo accounts | Yes |
| Open accounts and deposit synthetic money | | At most 10 accounts, R10,000 for each deposit, no overdraft | As a guest | Yes |
| Make a payment | | From and to own demo accounts, or to another bank | Also from their own account | Yes |
| Run the failure lab | | Except "Crash the bank" | Except "Crash the bank" | Yes |
| Decide, retry, review or return a payment, close a difference | | | | Yes |
| Change how a bank or the central bank behaves | | | | Yes |
| Check every invariant, metrics | | | | Yes |

A customer has the guest's columns only where guests are let in ([ADR-0032](../adr/0032-customers-look-around.md)). The operator is not a customer and has no own account.

Banks are none of these. They show a token of their own and reach only `/participants/{their code}`.

The lists are in `WebSecurity`. Whatever is not on them belongs to the operator, so a new endpoint is closed to everyone else until somebody adds it. `GuestAccessTest` tries every endpoint of the running application against a second list.

Why guests may do this much is in [ADR-0025](../adr/0025-guests-may-use-money-of-their-own.md), and what is left out of their answers in [ADR-0016](../adr/0016-guest-access.md).

## The operator

There is one operator login, from the configuration. Every decision needs a reason and is stored for ever with the name that signed in.

**No second approval.** In a bank, a refund decided by hand needs two people. That needs two identities, and here several people would share one password, so a second approval would prove nothing. A real console would take its users from the company's single sign-on, and then ask for the second person where money moves.

## Limits for each address

Counted where the login is on, for everybody except banks. Above a limit the answer is `429` with `Retry-After`, and the metric `settle_http_requests_refused_total` counts it.

| Requests | At once, after a pause | Then per minute |
|---|---|---|
| All | 300 | 1,200 |
| That change something, including logins | 60 | 60 |
| That check whole tables (`/ops/invariants`, the lab's comparison of books) | 10 | 20 |

One address may have 8 requests in progress. At most 2 whole-table checks run at the same time, whoever asks. An open page of the console asks about 60 times a minute, so several people in one office fit.

The [login](../deployment.md#what-protects-the-public-deployment) and the [sign-up](../design/customer-accounts.md#limits) have limits of their own besides these.

The numbers are in `settle.http.limits`. `SETTLE_LIMITS_ENABLED=true` turns them on without a login, and `false` turns them off. They are kept in memory: a restart forgets them, and two instances allow twice as much.

### Behind a proxy

Settle sees the proxy's address, not the visitor's. It takes the visitor's from `X-Forwarded-For` if `SERVER_FORWARD_HEADERS_STRATEGY=native` is set. A caller can write anything into that header, and each proxy adds the address it really saw at the end. So Settle reads it from the end and stops at the first address that is not one of its proxies, which `SERVER_TOMCAT_REMOTEIP_TRUSTED_PROXIES` lists. `render.yaml` names Cloudflare's [published ranges](https://www.cloudflare.com/ips/), because Cloudflare stands in front of Render. If the ranges change, visitors through a new one share its address and its limits until the list is updated.

For IPv6 the first 64 bits count as one address, because one household usually has all of the rest.

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `SETTLE_SECURITY_ENABLED` | `false` | Requires a login, and the banks' token |
| `SETTLE_GUEST_ENABLED` | `false`; `true` in `render.yaml` | Lets guests in |
| `SETTLE_SIGN_UP_ENABLED` | `true` | Lets people open an account |
| `SETTLE_LIMITS_ENABLED` | As the login | Limits for each address |
