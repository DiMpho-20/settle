# Deploying Settle

Settle runs online as three pieces on [Render](https://render.com), described in [`render.yaml`](../render.yaml) (a Render Blueprint):

| Piece | Render type | Reachable from | Plan (Dec 2026) |
|---|---|---|---|
| `settle-core` (API, operator desk, failure lab) | Web service | The internet, behind the operator login | `0.5c-512mb`, $7/month |
| `sim-bank-a` (the simulated bank) | Private service | Only `settle-core`, over Render's private network | `0.5c-512mb`, $7/month |
| `settle-db` (PostgreSQL 18) | Render Postgres | Only Render services (`ipAllowList: []`) | `0.1c-256mb`, $6/month |

That comes to about **$20 a month**. Everything runs in Frankfurt, which is the closest Render region to South Africa.

> Simulation only. The deployed app moves synthetic money between synthetic accounts and a simulated bank. It never connects to a real bank.

## Why Render, and why not the free tiers

- **It's always on.** Settle's outbox worker and resolution sweep run in the background, and the simulated bank answers asynchronously. Render's free web services sleep after 15 minutes without traffic, which would stop all three, and free Postgres databases expire after 30 days.
- **The bank stays private.** The simulated bank has admin endpoints that change how it behaves. As a private service it has no public URL. Free instances can only be public web services.
- **PostgreSQL 18 is managed.** Render Postgres offers version 18, the version Settle is built and tested on, with backups.
- **Neon isn't a good fit here.** It offers a free Postgres, but its compute scales to zero after 5 minutes idle. Settle checks its outbox every half second, so the database would never idle. It would use up the free 100 CU-hours in about two weeks, and on the paid plan the same usage costs about as much as Render's database.
- **The cheaper alternative is Railway.** It charges $5 a month plus usage and runs the official `postgres:18` image. It would probably cost $8–12 a month for this setup, but the configuration in this repository targets Render.

## What protects the public deployment

The Blueprint sets `SETTLE_SECURITY_ENABLED=true`. With that on:

- **Operator login.** Every page and endpoint needs the operator login, except `/actuator/health`, the sign-in page and the participant callback. That covers the desk, the failure lab, the API, Swagger and the `/ops` repairs.
  - Browsers sign in with a form. They get a session protected by a CSRF token.
  - Scripts use HTTP Basic, for example `SETTLE_USER=… SETTLE_PASSWORD=… SETTLE_URL=https://… ./scripts/demo.sh`.
- **Startup checks.** Settle refuses to start if the operator password is shorter than 12 characters or the participant token is missing.
- **Participant token.** Status reports to `/participants/{code}/status-reports` must carry the `Settle-Participant-Token` header. Render generates the token once and gives it to both services through the `settle-participants` environment group. Without it, anyone could clear or reverse a payment.
- **Least privilege.** The application connects as `settle_app`, which cannot update or delete ledger history. Flyway creates that role on first start, using the owner credentials from the database's connection string.
- **Failure lab.** Running a scenario changes how the simulated bank treats *every* payment until the scenario ends. Only the signed-in operator can start one, and leaving the page puts the bank back to normal.

## First deployment

These steps are done by the account owner in the Render dashboard.

1. Create a Render account and add a payment method. The paid plans above need one.
2. **New → Blueprint**, connect GitHub, choose the `settle` repository and the `main` branch.
3. When Render asks for the values marked `sync: false`, enter:
   - `SETTLE_OPERATOR_USERNAME`: the operator's user name.
   - `SETTLE_OPERATOR_PASSWORD`: a password of at least 12 characters. Keep it in a password manager. It is never stored in the repository.
4. Click **Apply**. Render creates the database, builds both Docker images and starts them. The first build takes several minutes.
5. Open `https://settle-core-XXXX.onrender.com`. You get the sign-in page. Sign in and the operator desk opens.
6. From your own machine, run the demo against it:

   ```bash
   SETTLE_URL=https://settle-core-XXXX.onrender.com SETTLE_USER=<user> SETTLE_PASSWORD=<password> ./scripts/demo.sh
   ```

`autoDeployTrigger: checksPass` makes Render redeploy only after CI passes on a new commit to `main`.

## Configuration reference

| Variable | Service | Meaning |
|---|---|---|
| `PORT` | both | Port the app listens on (8080 Settle, 8090 bank) |
| `SETTLE_DATABASE_URL` | settle-core | `postgres://user:password@host:port/db` from Render; turned into the JDBC URL and the owner credentials |
| `SETTLE_DB_URL`, `SETTLE_DB_OWNER`, `SETTLE_DB_OWNER_PASSWORD` | settle-core | Explicit alternatives to `SETTLE_DATABASE_URL` (used by Docker Compose) |
| `SETTLE_DB_USER`, `SETTLE_DB_PASSWORD` | settle-core | The least-privileged application role and its password (generated on Render) |
| `SETTLE_SIMA_HOSTPORT` or `SETTLE_SIMA_URL` | settle-core | Where the simulated bank is |
| `SETTLE_SECURITY_ENABLED` | settle-core | Turns the login and participant token on (off by default) |
| `SETTLE_OPERATOR_USERNAME`, `SETTLE_OPERATOR_PASSWORD` | settle-core | The operator login |
| `SETTLE_PARTICIPANT_TOKEN` | both | Shared secret on status reports |
| `SIM_SETTLE_HOSTPORT` or `SIM_SETTLE_URL` | sim-bank-a | Where the bank sends status reports |
| `JAVA_TOOL_OPTIONS` | both | JVM sized for a 512 MB instance (`-XX:MaxRAMPercentage=70 -XX:+UseSerialGC`) |

## Rehearsed locally

The Blueprint's settings were rehearsed with Docker Compose before the first deployment:

- the same variables,
- a `postgres://` URL whose password contains `@`, `:` and `/`,
- 512 MB memory limits.

Results:

- Settle started and ran its migrations as the owner, then connected as `settle_app`.
- Without a login, the API answered 401 and browsers were sent to the sign-in page. A status report without the token got 401.
- `demo.sh` with the operator login ran all six steps. The payment to an account at the simulated bank cleared over the private network with the token, and the payment to an unknown account was reversed.
- Memory after the demo: settle-core about 215 MB and the bank about 170 MB, both of 512 MB.

## Known limits of the deployed demo

- **The bank's books live in memory.** The bank has no persistent disk, so a redeploy or restart forgets its accounts and processed instructions. Settle's own records in PostgreSQL are kept. Crash-and-recover demos with the bank's journal are for Docker Compose.
- **There is one operator login.** It has no roles and no rate limiting on sign-in. That is enough for a portfolio demo, but a real operator console would use single sign-on.
- **The database is small.** The `0.1c-256mb` plan has 256 MB of memory, which is plenty for a demo. It can be upgraded in the dashboard without losing data.
