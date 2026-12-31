#!/usr/bin/env bash
# Puts a restored database into use: stops Settle, gives the two databases each other's place and
# starts Settle again. The old database is kept under a new name. For docker compose only; on another
# host do the same steps there.
#
#   scripts/use-restored.sh [restored database]      default: settle_restored
set -euo pipefail

RESTORED="${1:-settle_restored}"
KEPT="settle_before_$(date -u +%Y%m%d_%H%M%S)"
[[ "$RESTORED" =~ ^[a-z_][a-z0-9_]*$ ]] || { echo "\"$RESTORED\" is not a plain database name" >&2; exit 1; }
sql() { docker compose exec -T postgres psql --username=settle --dbname=postgres --quiet --no-align --tuples-only --set=ON_ERROR_STOP=1; }

[ -n "$(echo "SELECT 1 FROM pg_database WHERE datname = '$RESTORED'" | sql)" ] \
  || { echo "there is no database $RESTORED; run scripts/restore.sh first" >&2; exit 1; }

docker compose stop settle-core
# Both or neither, so that there is always a database called settle. Fails if anything is still connected.
printf 'BEGIN; ALTER DATABASE settle RENAME TO %s; ALTER DATABASE %s RENAME TO settle; COMMIT;\n' "$KEPT" "$RESTORED" | sql
docker compose up -d settle-core

for _ in $(seq 60); do
  if curl -fsS "${SETTLE_URL:-http://localhost:8080}/actuator/health" > /dev/null 2>&1; then
    echo "Settle runs on the restored database. The old one is kept as $KEPT."
    exit 0
  fi
  sleep 1
done
echo "Settle did not start within a minute; see: docker compose logs settle-core" >&2
exit 1
