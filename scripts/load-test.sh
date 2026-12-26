#!/usr/bin/env bash
# Measures throughput and latency of a running Settle (docker compose up), then checks that no
# money went missing. Prints the tables of docs/design/load-testing.md. Takes about 10 minutes.
#
#   ./scripts/load-test.sh                      # all three workloads
#   WORKLOADS=on-us DURATION=10s ./scripts/load-test.sh
#
# It makes tens of thousands of payments, so use a database you do not mind filling.
# Simulation only: accounts and money are synthetic.
set -euo pipefail
cd "$(dirname "$0")/.."

WORKLOADS="${WORKLOADS:-on-us hot off-us}"
DURATION="${DURATION:-30s}"
SHARES="${SHARES:-50 80}"   # percent of the measured limit

k6() { # k6 <workload> <rate> <duration> : one row of results; rate 0 finds the limit
  # A slow or failed payment is part of the row, so a failed threshold does not end the script.
  docker compose run --rm -T -e WORKLOAD="$1" -e RATE="$2" -e DURATION="$3" \
    -e SETTLE_USER="${SETTLE_USER:-}" -e SETTLE_PASSWORD="${SETTLE_PASSWORD:-}" k6 2>/tmp/settle-load.log | grep '^|' \
    || { cat /tmp/settle-load.log >&2; exit 1; }
}

sql() {
  docker compose exec -T postgres psql -U settle -d settle -qAt -F ' | ' -c "SET search_path = settle; $1"
}

wait_until_nothing_is_in_flight() {
  for _ in $(seq 1 120); do
    [ "$(sql 'SELECT count(*) FROM payment WHERE next_check_at IS NOT NULL')" = 0 ] && return
    sleep 1
  done
  echo "Some payments have no outcome after two minutes." >&2
}

echo "Warming up..." >&2
for workload in $WORKLOADS; do k6 "$workload" 0 15s > /dev/null; done
wait_until_nothing_is_in_flight

outcomes=""
echo "| Workload | Load | Payments/s | Median | p95 | p99 | Slowest | Failed |"
echo "|---|---|---|---|---|---|---|---|"
for workload in $WORKLOADS; do
  row=$(k6 "$workload" 0 "$DURATION")
  echo "$row"
  limit=$(echo "$row" | awk -F'|' '{print int($4)}')
  wait_until_nothing_is_in_flight
  for share in $SHARES; do
    rate=$((limit * share / 100))
    since=$(sql 'SELECT now()')
    k6 "$workload" "$rate" "$DURATION"
    wait_until_nothing_is_in_flight
    if [ "$workload" = off-us ]; then
      outcomes+="| $rate/s arriving | $(sql "
        SELECT count(*), count(*) FILTER (WHERE state IN ('CLEARED', 'SETTLED')),
               round(percentile_cont(0.5)  WITHIN GROUP (ORDER BY took)::numeric, 2) || ' s',
               round(percentile_cont(0.95) WITHIN GROUP (ORDER BY took)::numeric, 2) || ' s',
               round(percentile_cont(0.99) WITHIN GROUP (ORDER BY took)::numeric, 2) || ' s'
          FROM (SELECT state, extract(epoch FROM cleared_at - created_at) AS took
                  FROM payment WHERE created_at > '$since' AND creditor_agent IS NOT NULL) p") |"$'\n'
    fi
  done
done

if [ -n "$outcomes" ]; then
  echo
  echo "Time until a payment to the other bank is CLEARED, one second of which the bank takes on purpose:"
  echo
  echo "| Load | Payments | Cleared | Median | p95 | p99 |"
  echo "|---|---|---|---|---|---|"
  printf '%s' "$outcomes"
fi

echo
echo "Books after $(sql 'SELECT count(*) FROM payment') payments:"
docker compose exec -T settle-core java -jar /app/app.jar --check-invariants
