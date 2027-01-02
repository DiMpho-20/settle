# Deploying Settle

Settle runs online for **$0**: the two applications on [Render](https://render.com)'s free tier and the database on [Neon](https://neon.com)'s free plan. The two Render services are described in [`render.yaml`](https://github.com/DiMpho-20/settle/blob/main/render.yaml), a Render Blueprint. The Neon database is created by hand once:

| Piece | Render type | Reachable from |
|---|---|---|
| `dm20-settle`: settle-core (API, operator desk, failure lab) | Free web service | The internet, behind the operator login |
| `dm20-settle-bank`: the simulated bank | Free web service | The internet, but it only serves callers holding the shared token |
| `settle`: PostgreSQL 18 | Neon Free project | Anyone holding the connection string, always over TLS |

Everything runs in Frankfurt (Neon's `AWS Europe Central 1`), the closest region to South Africa.

Why not Render's own free database: it expires 30 days after it is created and is deleted after a further 14 days. Neon's free database does not expire.

> Simulation only. The deployed app moves synthetic money between synthetic accounts and a simulated bank. It never connects to a real bank.

## What the free tier means for Settle

These are the free-tier rules as of January 2027, and how Settle copes with each:

| Free-tier rule | Effect on Settle | What the setup does about it |
|---|---|---|
| A web service sleeps after 15 minutes without inbound traffic and takes about a minute to wake | Settle itself then needs close to two minutes to start on the free instance's shared CPU (103 seconds on the first deployment), so the first visit after a quiet spell can wait two to three minutes. While Settle sleeps, its outbox and resolution workers stop | Nothing is lost: the outbox and the resolution sweep pick up where they stopped when Settle wakes |
| The bank sleeps too | An instruction sent to a sleeping bank times out | Settle pings the bank every 10 minutes while Settle is awake (`SETTLE_SWITCH_KEEP_AWAKE_INTERVAL`). It retries an instruction up to 40 times (`SETTLE_OUTBOX_MAXATTEMPTS`) and waits 3 minutes before an instruction expires (`SETTLE_INSTRUCTION_LIFETIME`), so a waking bank still gets it. Rehearsed: a payment sent while the bank was down for 60 seconds ended CLEARED, not refunded |
| Free web services can't receive private-network traffic | Settle and the bank must call each other over their public `https://…onrender.com` URLs | Every bank endpoint except `/actuator/health` needs the shared `Settle-Participant-Token`, and Settle sends it on every call |
| 750 free instance hours a month for the whole workspace, and sleeping doesn't count | Two services awake all the time would need about 1,460 hours | They only run while someone uses the demo, so this is fine for occasional use |
| Neon Free: 100 compute hours (CU-hours) a project a month, 1 GB of storage. The database suspends after 5 minutes without queries and wakes in well under a second | Settle queries the database every half second while it is awake, so the database is awake exactly while Settle is, plus 5 minutes | Fix the compute size at 0.25 CU (minimum and maximum). Settle keeps the bank awake, so the two Render services share the 750 hours about equally: at most about 375 hours of Settle, which is about 94 CU-hours. If the month's CU-hours still run out, Neon suspends the database until the next month. Nothing is deleted |
| Settle wakes from sleep | A sleeping Render service is stopped, so Settle starts from scratch and opens new connections | The first connection wakes the database. The pool waits up to 5 seconds for a connection, which is enough |
| No persistent disks | The bank's books are in memory and reset when it sleeps or restarts | Settle's own records are in PostgreSQL and are kept. Crash-and-recover demos with the bank's journal are for Docker Compose. A bank that forgot its books also sends statements without those payments, so reconciliation reports them as `MISSING_FROM_STATEMENT` |

## What protects the public deployment

The Blueprint sets `SETTLE_SECURITY_ENABLED=true`. With that on:

- **Operator login.** Every Settle page and endpoint needs the operator login, except `/actuator/health` (with `/actuator/health/jobs`, which shows only job names and durations), the homepage, the pages to log in and sign up, and the participant callback. That covers the desk, the failure lab, the API, Swagger and the `/ops` repairs.
  - Browsers sign in with a form and get a session protected by a CSRF token.
  - Scripts use HTTP Basic, for example `SETTLE_USER=… SETTLE_PASSWORD=… SETTLE_URL=https://… ./scripts/demo.sh`. The scripts that make a bank fail also need `SETTLE_PARTICIPANT_TOKEN` and the bank's address in `SIM_BANK_A_URL`.
- **Guests, if wanted.** `SETTLE_GUEST_ENABLED=true` adds "Look around as a guest" to the sign-in page. A guest sees no names, and can use demo accounts of their own and the failure lab ([what exactly](operations/access.md)). The Blueprint turns it on.
- **Limits for each address.** One visitor cannot use up the small free server ([the numbers](operations/access.md#limits-for-each-address)).
- **Customers.** Anybody can sign up with a name, an email and a password, and gets a practice account. They reach that account, and the console as a guest does ([ADR-0031](adr/0031-customer-accounts.md), [ADR-0032](adr/0032-customers-look-around.md)). Their name, email and password hash are in the table `customer` in Neon, and their notes in `customer_payment_note`. `SETTLE_SIGN_UP_ENABLED=false` closes sign-up; those who have an account keep it.
- **Body limit.** Both applications refuse a request body larger than 64 KB with 413, counting it if its length is not declared.
- **Slow guessing.** After five failed logins from one address, further ones are refused for a second, then for twice as long after each failure, up to a minute. Attempts sent at the same moment are counted when they begin, so a flood of guesses gets no more tries than single ones. Requests with the right password wait for each other for a moment. Behind Render's proxy the address comes from the `X-Forwarded-For` header (`SERVER_FORWARD_HEADERS_STRATEGY=native`), read from its end so that a caller cannot choose it ([how](operations/access.md#behind-a-proxy)).
- **Startup checks.** Settle refuses to start if the operator password is shorter than 12 characters or the shared token is missing.
- **Shared token, both ways.** Render generates the token once and gives it to both services through the `settle-participants` environment group.
  - The bank must send it with status reports and payments, or Settle answers 401. Without it, anyone could clear or reverse a payment, or credit an account.
  - With more than one bank, give each a secret of its own. Otherwise one could speak for another.
  - It is checked before the body is read, so a caller without it cannot make Settle hold one.
  - Settle sends it on every call to the bank, and the bank answers 401 without it. Without it, anyone could read the bank's accounts or change its failure behaviour.
- **Least privilege.** Settle connects as `settle_app`, which cannot update or delete ledger history or write a balance. Flyway creates that role on first start, using the owner credentials from the database's connection string (`neondb_owner` on Neon, which may create roles). Neon refuses a weak password for a role created this way; the one Render generates is long enough.
- **Encrypted database connection.** The `sslmode=require` and `channel_binding=require` of Neon's connection string are passed on to the JDBC driver.
- **Failure lab.** A run is a payment of its own and leaves other payments alone. The free bank has no disk and keeps its books in memory, so "Crash the bank" is not offered there, and after a restart it answers that its statement for the time before is lost ([ADR-0021](adr/0021-a-lab-run-breaks-one-payment.md)).

## First deployment

These steps are done by the account owner in the Neon and Render dashboards. Neither needs a card for the free tier.

1. **Create the database on Neon.** Sign in to [Neon](https://console.neon.tech) and create a project:
   - name `settle`, PostgreSQL 18, region AWS Europe Central 1 (Frankfurt);
   - under the compute's settings, set both the minimum and the maximum size to **0.25 CU**;
   - click **Connect**, turn **Connection pooling off** and copy the connection string. It starts with `postgresql://neondb_owner:` and ends with `?sslmode=require&channel_binding=require`.

   Use the direct string, not the pooled one (with `-pooler` in its host name). Neon's pooler hands a connection to another client between transactions, while Settle sets its time limits once per connection and Flyway holds a lock for the whole migration. Settle has its own pool of 10 connections.
2. Sign in to Render, then choose **New → Blueprint**.
3. Connect GitHub, choose the `settle` repository and the `main` branch.
4. When Render asks for the values marked `sync: false`, enter:
   - `SETTLE_DATABASE_URL`: the Neon connection string from step 1.
   - `SETTLE_OPERATOR_USERNAME`: the operator's user name.
   - `SETTLE_OPERATOR_PASSWORD`: a password of at least 12 characters. Keep it in a password manager. It is never stored in the repository.
5. Click **Apply**. Render builds both Docker images and starts them. The first build takes several minutes. On its first start Settle creates its tables in Neon.
6. **Check the two URLs.** The Blueprint assumes `https://dm20-settle.onrender.com` and `https://dm20-settle-bank.onrender.com`. If Render gave either service a different URL (shown at the top of its page), set it under **Environment** and save. Each change redeploys the service.
   - `SETTLE_SIMA_URL` on `dm20-settle` is the bank's URL.
   - `SIM_SETTLE_URL` on `dm20-settle-bank` is Settle's URL.
7. Open Settle's URL. You get the homepage, which anyone can see. Choose **Log in** and sign in, and the overview opens.
8. From your own machine, run the demo against it:

   ```bash
   SETTLE_URL=https://dm20-settle.onrender.com SETTLE_USER=<user> SETTLE_PASSWORD=<password> ./scripts/demo.sh
   ```

`autoDeployTrigger: checksPass` makes Render redeploy only after CI passes on a new commit to `main`. New variables in `render.yaml` arrive when Render syncs the Blueprint: open the Blueprint in the dashboard and check that its last sync is the new commit, or press **Manual sync**.

## Moving to paid plans later

To get an always-on demo whose bank is never on the public internet (about $20 a month in December 2026):

- Set `plan: 0.5c-512mb` on both services.
- Make the bank `type: pserv`, a private service. Remove its `healthCheckPath`.
- Point Settle at it with `SETTLE_SIMA_HOSTPORT` (`fromService … property: hostport`) instead of `SETTLE_SIMA_URL`, and the bank at Settle with `SIM_SETTLE_HOSTPORT`.
- Keep the Neon database, or move to a paid database on Render (`0.1c-256mb`, $6/month, with `SETTLE_DATABASE_URL` `fromDatabase … property: connectionString`) so that it can be reached from Render's private network only. The keep-awake ping and the longer timings can then go.

## Configuration reference

| Variable | Service | Meaning |
|---|---|---|
| `PORT` | both | Port the app listens on (8080 Settle, 8090 bank) |
| `SETTLE_DATABASE_URL` | Settle | `postgresql://user:password@host[:port]/db[?sslmode=…&channel_binding=…]` from Neon or Render; turned into the JDBC URL and the owner credentials |
| `SETTLE_DB_URL`, `SETTLE_DB_OWNER`, `SETTLE_DB_OWNER_PASSWORD` | Settle | Explicit alternatives to `SETTLE_DATABASE_URL` (used by Docker Compose) |
| `SETTLE_DB_USER`, `SETTLE_DB_PASSWORD` | Settle | The least-privileged application role and its password (generated on Render) |
| `SETTLE_SIMA_URL` or `SETTLE_SIMA_HOSTPORT` | Settle | Where the simulated bank is |
| `SETTLE_SECURITY_ENABLED` | Settle | Turns the login and the token check on (off by default) |
| `SETTLE_OPERATOR_USERNAME`, `SETTLE_OPERATOR_PASSWORD` | Settle | The operator login |
| `SETTLE_GUEST_ENABLED` | Settle | Lets visitors use the console without an account (off by default, on in the Blueprint) |
| `SETTLE_LIMITS_ENABLED` | Settle | Limits for each address; on with the login unless set |
| `SERVER_FORWARD_HEADERS_STRATEGY`, `SERVER_TOMCAT_REMOTEIP_TRUSTED_PROXIES` | Settle | `native`, and the proxies whose word about a visitor's address counts |
| `SETTLE_SIGN_UP_ENABLED` | Settle | Whether new customers can sign up, where a login is required (on by default) |
| `SETTLE_SIMA_TOKEN`, `SETTLE_SIMB_TOKEN` | Settle | A secret for one bank alone. That bank gets the same value as `SIM_SETTLE_TOKEN` |
| `SETTLE_SIMB_URL` | Settle | Where a second bank is. Without it there is only one |
| `SETTLE_MAX_CONNECTIONS` | Settle | Connections held at once, `1000` for 512 MB of memory |
| `SETTLE_PARTICIPANT_TOKEN` | both | Shared secret between Settle and the bank |
| `SETTLE_SWITCH_KEEP_AWAKE_INTERVAL` | Settle | Ping participants this often while awake (off by default) |
| `SETTLE_OUTBOX_MAXATTEMPTS`, `SETTLE_INSTRUCTION_LIFETIME`, `SETTLE_REPORT_DEADLINE` | Settle | Longer timings for a bank that may be asleep |
| `SIM_SETTLE_URL` or `SIM_SETTLE_HOSTPORT` | bank | Where the bank sends status reports |
| `JAVA_TOOL_OPTIONS` | both | JVM sized for a 512 MB instance (`-XX:MaxRAMPercentage=70 -XX:+UseSerialGC`) |

## Rehearsed locally

The Blueprint's settings were rehearsed with Docker Compose before the first deployment:

- the same variables,
- a `postgres://` URL whose password contains `@`, `:` and `/`,
- 512 MB memory limits.

Results:

- Settle ran its migrations as the owner, then connected as `settle_app`.
- Without a login, Settle answered 401 and browsers were sent to the sign-in page. A status report without the token got 401.
- The bank's health check was open, but its accounts and admin endpoints answered 401 without the token. The failure lab, going through Settle, worked.
- `demo.sh` with the operator login ran all six steps: the payment to the bank cleared and the payment to an unknown account was reversed.
- With the bank stopped for 60 seconds while a payment was sent, the payment ended CLEARED once the bank was back.
- Memory after the demo: Settle about 215 MB and the bank about 170 MB, both of 512 MB.

That rehearsal used PostgreSQL in Docker, not Neon. The move to Neon (January 2027) was checked against Neon's documentation and by tests of how the connection string is read, but it has not been tried against a Neon database before the first deployment.

## Known limits of the deployed demo

- **One operator login.** Besides it there are customers, who have only their own account, and guests, who have demo accounts of their own. That is enough for a portfolio demo, but a real operator console would use single sign-on.
- **No emails.** An address is not checked when somebody signs up, and a forgotten password cannot be reset.
- **Slow first visit.** The first visit after a quiet spell can wait two to three minutes while Render wakes the service and Settle starts (103 seconds on the first deployment). The bank, which Settle wakes with its first ping, takes about as long again.
