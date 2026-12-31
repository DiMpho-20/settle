#!/usr/bin/env bash
# Writes a backup of Settle's database to a file, and a checksum next to it. Settle can keep running:
# the backup is the database as it was at one moment.
#
#   scripts/backup.sh [file]              default: backups/settle-<UTC time>.dump
#
# By default this uses the database of docker compose. For another one, set SETTLE_PG to what runs
# PostgreSQL's own programs against it, and SETTLE_DB_OWNER and SETTLE_DB_NAME if they are not "settle":
#   SETTLE_PG="env PGHOST=db.example.org PGPASSWORD=... " scripts/backup.sh
#
# The file holds everything in the database, so keep it where only an operator can read it.
set -euo pipefail
umask 077

PG="${SETTLE_PG:-docker compose exec -T postgres}"
OWNER="${SETTLE_DB_OWNER:-settle}"
DATABASE="${SETTLE_DB_NAME:-settle}"
FILE="${1:-backups/settle-$(date -u +%Y%m%dT%H%M%SZ).dump}"

[ ! -e "$FILE" ] || { echo "$FILE exists already; a backup is never overwritten" >&2; exit 1; }
mkdir -p "$(dirname "$FILE")"
trap 'rm -f "$FILE.part"' EXIT

# Written under another name first, so that an interrupted backup is never taken for a whole one.
$PG pg_dump --username="$OWNER" --dbname="$DATABASE" --format=custom --schema=settle > "$FILE.part"
$PG pg_restore --list < "$FILE.part" | grep "TABLE DATA settle posting" > /dev/null \
  || { echo "the backup does not contain the ledger" >&2; exit 1; }
mv "$FILE.part" "$FILE"
(cd "$(dirname "$FILE")" && sha256sum "$(basename "$FILE")" > "$(basename "$FILE").sha256")
echo "$FILE ($(wc -c < "$FILE") bytes)"
