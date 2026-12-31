# Several instances

Two or more Settle processes can work on one database. They need no configuration for it and do not know of each other. Why it works, and what keeps them apart, is in [ADR-0015](../adr/0015-several-instances-share-only-the-database.md).

## Try it

```bash
docker compose -f compose.yaml -f compose.instances.yaml up --build
```

This starts two instances, and a gateway (nginx) on <http://localhost:8080> that sends each request to one of them in turn. The header `X-Served-By` of an answer says which one it was. In a second terminal:

```bash
./scripts/demo-instances.sh
```

| Step | What to see |
|---|---|
| 1. One request, ten times at once | Both instances answer, all with the same payment. The money leaves the account once |
| 2. Twenty payments, one instance is killed in the middle | Clients that got no answer repeat the request. All twenty payments are taken, each once |
| 3. The other instance goes on | It finishes what the killed one had started |
| 4. The books are checked | `All checks passed.` |

The console, the failure lab and `scripts/demo.sh` work as with one instance. To stop: `docker compose -f compose.yaml -f compose.instances.yaml down`.

Without Docker Compose, start the second process with the same database settings and another port (`PORT=8081`).

## Watch it

With `-f compose.observability.yaml` as a third file, Prometheus asks both instances. The dashboard counts what is in the database once, although both report it, and adds up what each one did.

## Rules for running several

- **The gateway must not repeat a request that an instance has received.** nginx does not for `POST`, and only tries the other instance if the first took no connection. The client decides, with its idempotency key.
- **Count the connections.** Each instance uses up to ten, and PostgreSQL allows 100 unless told otherwise.
- **Banks can have any address that reaches an instance.** Which one receives a report does not matter.
- **Settings belong to all of them.** The operator's login, the banks' token and the time limits have to be the same everywhere. If the database password of the application changes, the next instance that starts sets it in PostgreSQL, and the others need a restart with the new one.
- **Upgrade with a short stop.** New migrations have not been tested with an old instance still running.

## How it is tested

`TwoInstancesTest` starts two real processes on an empty database, sends duplicates and competing payments to both at once, and kills one while payments are being made. The [chaos runs](../design/chaos-testing.md) use two instances. In CI, the Compose job runs `demo-instances.sh`.
