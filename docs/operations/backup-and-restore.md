# Backup and restore

PostgreSQL holds everything Settle knows: the ledger, payments, idempotency keys, the outbox and what banks sent. A backup of the database is therefore a backup of Settle. It also contains the sessions of people who were signed in, which end 30 minutes after their last use. The simulated bank keeps its own books in its own volume, and like a real bank it is not part of this.

The scripts use the database of `docker compose`. For another server set `SETTLE_PG` to whatever runs PostgreSQL's programs against it, as described at the top of each script.

## Create a backup

```bash
scripts/backup.sh                       # backups/settle-20261231T180000Z.dump
```

Settle can keep running. `pg_dump` reads everything as it was at one moment, so no payment is half in the backup. The file appears under its name only once it is complete, and is never overwritten. Next to it is a checksum.

The file holds all payments and accounts, and is not encrypted. Keep it where only an operator can read it, and keep a copy on another machine. Git ignores the `backups` folder.

## Verify it

A backup counts only once it has been restored. This does so without touching the database in use:

```bash
scripts/restore.sh backups/settle-20261231T180000Z.dump
```

It checks the checksum, restores into a **new** database (`settle_restored`), prints how far the data goes, brings a copy from an older version up to date with Settle's migrations, and runs every invariant check on it. The exit code is 0 only if all of that worked. Afterwards the copy can be dropped:

```bash
docker compose exec postgres dropdb -U settle settle_restored
```

## Recover the application

```bash
scripts/restore.sh backups/settle-20261231T180000Z.dump
scripts/use-restored.sh
```

The second script stops Settle, gives the restored database the name `settle`, keeps the old one as `settle_before_<time>` and starts Settle again. A backup from an older version was already brought up to date by `restore.sh`, in the copy.

On a new server without the application's role, set `SETTLE_DB_PASSWORD` for `restore.sh`. A backup holds the permissions of the role but not the role.

## Check the money after a restore

1. `restore.sh` has already run the invariant checks. To repeat them on the running system: `docker compose exec settle-core java -jar /app/app.jar --check-invariants`.
2. **Everything after the backup is missing**, and a backup cannot tell what it was. What the other banks know can:
    - Payments that were in flight at the backup are asked about or sent again. They have the same message ids as before, so a bank that has paid one does not pay it again.
    - Payments made *after* the backup are unknown to Settle. If a bank paid one, its next statement lists it, and reconciliation raises `UNKNOWN_PAYMENT`. The customer has to be debited by a new entry, which today needs a person with access to the ledger.
    - Clients that repeat a request from that time get a new payment, because its idempotency key is gone too. Compare with the banks' statements before clients are let back in.
3. A cycle that settled after the backup is settled again from the restored data. The simulated central bank lives in the same database, so it has forgotten that settlement as well, and moves the money again. A real one would recognise the reference `settlement:<cycle>` and repeat its earlier answer. If its amounts differ from the restored ones, Settle does not settle the cycle and a person has to compare them.

The way to lose less is to back up more often, or to archive PostgreSQL's write-ahead log, which allows a restore to any moment. That is not set up here.

## How it is tested

`BackupAndRestoreTest` runs the scripts against PostgreSQL. It compares every table row by row with the original, checks that the application's role still cannot change history and that the triggers came along, and requires that a damaged file, an existing target and a failed backup are refused. In CI, the Compose job backs up a used database, restores it, switches over and runs the demo again on it.
