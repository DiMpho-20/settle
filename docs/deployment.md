# Deploying Settle

Settle runs online on [Render](https://render.com)'s **free tier ($0)**. Three pieces are described in [`render.yaml`](https://github.com/DiMpho-20/settle/blob/main/render.yaml), a Render Blueprint:

| Piece | Render type | Reachable from |
|---|---|---|
| `dm20-settle`: settle-core (API, operator desk, failure lab) | Free web service | The internet, behind the operator login |
| `dm20-settle-bank`: the simulated bank | Free web service | The internet, but it only serves callers holding the shared token |
| `settle-db`: PostgreSQL 18 | Free Render Postgres | Only Render services (`ipAllowList: []`) |

Everything runs in Frankfurt, the closest Render region to South Africa.

> Simulation only. The deployed app moves synthetic money between synthetic accounts and a simulated bank. It never connects to a real bank.

## What the free tier means for Settle

These are Render's free-tier rules as of December 2026, and how Settle copes with each:

| Free-tier rule | Effect on Settle | What the setup does about it |
|---|---|---|
| A web service sleeps after 15 minutes without inbound traffic and takes about a minute to wake | The first visit after a quiet spell waits about a minute. While Settle sleeps, its outbox and resolution workers stop | Nothing is lost: the outbox and the resolution sweep pick up where they stopped when Settle wakes |
| The bank sleeps too | An instruction sent to a sleeping bank times out | Settle pings the bank every 10 minutes while Settle is awake (`SETTLE_SWITCH_KEEP_AWAKE_INTERVAL`). It retries an instruction up to 40 times (`SETTLE_OUTBOX_MAXATTEMPTS`) and waits 3 minutes before an instruction expires (`SETTLE_INSTRUCTION_LIFETIME`), so a waking bank still gets it. Rehearsed: a payment sent while the bank was down for 60 seconds ended CLEARED, not refunded |
| Free web services can't receive private-network traffic | Settle and the bank must call each other over their public `https://…onrender.com` URLs | Every bank endpoint except `/actuator/health` needs the shared `Settle-Participant-Token`, and Settle sends it on every call |
| 750 free instance hours a month for the whole workspace, and sleeping doesn't count | Two services awake all the time would need about 1,460 hours | They only run while someone uses the demo, so this is fine for occasional use |
| A free Postgres database **expires 30 days after creation**, and is deleted after a further 14-day grace period. Only one free database per workspace, 1 GB, no backups | The demo's data disappears after about 6 weeks | Before day 30, either upgrade the database to the paid `0.1c-256mb` plan ($6/month, keeps the data) or delete it and apply the Blueprint again for a fresh, empty demo |
| No persistent disks | The bank's books are in memory and reset when it sleeps or restarts | Settle's own records are in PostgreSQL and are kept. Crash-and-recover demos with the bank's journal are for Docker Compose. A bank that forgot its books also sends statements without those payments, so reconciliation reports them as `MISSING_FROM_STATEMENT` |

## What protects the public deployment

The Blueprint sets `SETTLE_SECURITY_ENABLED=true`. With that on:

- **Operator login.** Every Settle page and endpoint needs the operator login, except `/actuator/health` (with `/actuator/health/jobs`, which shows only job names and durations), the sign-in page and the participant callback. That covers the desk, the failure lab, the API, Swagger and the `/ops` repairs.
  - Browsers sign in with a form and get a session protected by a CSRF token.
  - Scripts use HTTP Basic, for example `SETTLE_USER=… SETTLE_PASSWORD=… SETTLE_URL=https://… ./scripts/demo.sh`.
- **Guests, if wanted.** `SETTLE_GUEST_ENABLED=true` adds "Look around as a guest" to the sign-in page. A guest can change nothing and sees no names ([ADR-0016](adr/0016-guest-access.md)). The Blueprint leaves it off.
- **Body limit.** Both applications refuse a request body larger than 64 KB with 413, counting it if its length is not declared.
- **Slow guessing.** After five failed logins from one address, further ones are refused for a second, then for twice as long after each failure, up to a minute. Behind Render's proxy the address comes from the `X-Forwarded-For` header (`SERVER_FORWARD_HEADERS_STRATEGY=native`). This has not been tried on Render yet.
- **Startup checks.** Settle refuses to start if the operator password is shorter than 12 characters or the shared token is missing.
- **Shared token, both ways.** Render generates the token once and gives it to both services through the `settle-participants` environment group.
  - The bank must send it with status reports and payments, or Settle answers 401. Without it, anyone could clear or reverse a payment, or credit an account.
  - With more than one bank, give each a secret of its own. Otherwise one could speak for another.
  - It is checked before the body is read, so a caller without it cannot make Settle hold one.
  - Settle sends it on every call to the bank, and the bank answers 401 without it. Without it, anyone could read the bank's accounts or change its failure behaviour.
- **Least privilege.** Settle connects as `settle_app`, which cannot update or delete ledger history. Flyway creates that role on first start, using the owner credentials from the database's connection string.
- **Failure lab.** A running scenario changes how the bank treats *every* payment until it ends. Only the signed-in operator can start one, and leaving the page puts the bank back to normal.

## First deployment

These steps are done by the account owner in the Render dashboard. No card is needed for the free tier.

1. Sign in to Render, then choose **New → Blueprint**.
2. Connect GitHub, choose the `settle` repository and the `main` branch.
3. When Render asks for the values marked `sync: false`, enter:
   - `SETTLE_OPERATOR_USERNAME`: the operator's user name.
   - `SETTLE_OPERATOR_PASSWORD`: a password of at least 12 characters. Keep it in a password manager. It is never stored in the repository.
4. Click **Apply**. Render creates the database, builds both Docker images and starts them. The first build takes several minutes.
5. **Check the two URLs.** The Blueprint assumes `https://dm20-settle.onrender.com` and `https://dm20-settle-bank.onrender.com`. If Render gave either service a different URL (shown at the top of its page), set it under **Environment** and save. Each change redeploys the service.
   - `SETTLE_SIMA_URL` on `dm20-settle` is the bank's URL.
   - `SIM_SETTLE_URL` on `dm20-settle-bank` is Settle's URL.
6. Open Settle's URL. You get the sign-in page. Sign in and the operator desk opens.
7. From your own machine, run the demo against it:

   ```bash
   SETTLE_URL=https://dm20-settle.onrender.com SETTLE_USER=<user> SETTLE_PASSWORD=<password> ./scripts/demo.sh
   ```

`autoDeployTrigger: checksPass` makes Render redeploy only after CI passes on a new commit to `main`.

## Moving to paid plans later

To get an always-on demo whose bank is never on the public internet (about $20 a month in December 2026):

- Set `plan: 0.5c-512mb` on both services.
- Make the bank `type: pserv`, a private service. Remove its `healthCheckPath`.
- Point Settle at it with `SETTLE_SIMA_HOSTPORT` (`fromService … property: hostport`) instead of `SETTLE_SIMA_URL`, and the bank at Settle with `SIM_SETTLE_HOSTPORT`.
- Set `plan: 0.1c-256mb` on the database. The keep-awake ping and the longer timings can then go.

## Configuration reference

| Variable | Service | Meaning |
|---|---|---|
| `PORT` | both | Port the app listens on (8080 Settle, 8090 bank) |
| `SETTLE_DATABASE_URL` | Settle | `postgres://user:password@host:port/db` from Render; turned into the JDBC URL and the owner credentials |
| `SETTLE_DB_URL`, `SETTLE_DB_OWNER`, `SETTLE_DB_OWNER_PASSWORD` | Settle | Explicit alternatives to `SETTLE_DATABASE_URL` (used by Docker Compose) |
| `SETTLE_DB_USER`, `SETTLE_DB_PASSWORD` | Settle | The least-privileged application role and its password (generated on Render) |
| `SETTLE_SIMA_URL` or `SETTLE_SIMA_HOSTPORT` | Settle | Where the simulated bank is |
| `SETTLE_SECURITY_ENABLED` | Settle | Turns the login and the token check on (off by default) |
| `SETTLE_OPERATOR_USERNAME`, `SETTLE_OPERATOR_PASSWORD` | Settle | The operator login |
| `SETTLE_GUEST_ENABLED` | Settle | Lets visitors look around without an account (off by default) |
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

## Known limits of the deployed demo

- **One operator login.** Besides guests, who only look, there are no roles. That is enough for a portfolio demo, but a real operator console would use single sign-on.
- **Slow first visit.** The first visit after a quiet spell waits about a minute while Settle wakes up.
