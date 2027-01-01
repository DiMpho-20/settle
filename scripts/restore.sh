#!/usr/bin/env bash
# Restores a backup into a NEW database, brings it to the version of this Settle and checks the books in it.
# The database in use is not touched.
#
#   scripts/restore.sh <file> [new database]      default: settle_restored
#
# Takes the same settings as scripts/backup.sh, and:
#   SETTLE_DB_USER, SETTLE_DB_PASSWORD   the application's role, created if this server does not have it
#   SETTLE_CHECK                         what checks the books of the database named in SETTLE_RESTORED
#
# docs/operations/backup-and-restore.md says how to put the restored database into use.
set -euo pipefail

PG="${SETTLE_PG:-docker compose exec -T postgres}"
OWNER="${SETTLE_DB_OWNER:-settle}"
APP="${SETTLE_DB_USER:-settle_app}"
FILE="${1:?usage: scripts/restore.sh <file> [new database]}"
export SETTLE_RESTORED="${2:-settle_restored}"

for name in "$SETTLE_RESTORED" "$APP"; do
  [[ "$name" =~ ^[a-z_][a-z0-9_]*$ ]] || { echo "\"$name\" is not a plain database or role name" >&2; exit 1; }
done

check_with_compose() {
  docker compose run --rm -T --no-deps \
    -e "SETTLE_DB_URL=jdbc:postgresql://postgres:5432/$SETTLE_RESTORED?currentSchema=settle" \
    settle-core java -jar /app/app.jar --check-invariants --migrate
}
sql() { $PG psql --username="$OWNER" --dbname="$1" --quiet --no-align --tuples-only --set=ON_ERROR_STOP=1; }

(cd "$(dirname "$FILE")" && sha256sum --check --quiet "$(basename "$FILE").sha256") \
  || { echo "$FILE is damaged, or its .sha256 file is missing; nothing was restored" >&2; exit 1; }

if [ -n "$(echo "SELECT 1 FROM pg_database WHERE datname = '$SETTLE_RESTORED'" | sql postgres)" ]; then
  echo "database $SETTLE_RESTORED exists already; nothing was restored" >&2
  exit 1
fi

# A backup holds the rights of the application's role, but not the role itself.
if [ -z "$(echo "SELECT 1 FROM pg_roles WHERE rolname = '$APP'" | sql postgres)" ]; then
  : "${SETTLE_DB_PASSWORD:?this server has no role $APP yet; set SETTLE_DB_PASSWORD to the password it should get}"
  echo "CREATE ROLE $APP LOGIN PASSWORD '${SETTLE_DB_PASSWORD//\'/\'\'}'" | sql postgres
fi

echo "CREATE DATABASE $SETTLE_RESTORED" | sql postgres
echo "GRANT CONNECT ON DATABASE $SETTLE_RESTORED TO $APP" | sql postgres
if ! $PG pg_restore --username="$OWNER" --dbname="$SETTLE_RESTORED" --single-transaction --exit-on-error < "$FILE"; then
  echo "the restore failed and was rolled back; database $SETTLE_RESTORED is empty and can be dropped" >&2
  exit 1
fi

echo "Restored into database $SETTLE_RESTORED:"
sql "$SETTLE_RESTORED" <<'SQL'
SELECT '  migrated to version ' || max(version::int) FROM settle.flyway_schema_history WHERE success;
SELECT '  ' || count(*) || ' journal entries, the last at ' || coalesce(max(created_at)::text, 'no time') FROM settle.journal_entry;
SELECT '  ' || count(*) || ' payments, ' || count(*) FILTER (WHERE next_check_at IS NOT NULL) || ' of them in flight' FROM settle.payment;
SQL

echo "Bringing the copy to the version of this Settle, if it is older, and checking the books:"
${SETTLE_CHECK:-check_with_compose}
