#!/usr/bin/env bash
# Shows two Settle instances working on one database, and one of them being killed, against
#   docker compose -f compose.yaml -f compose.instances.yaml up --build
# Simulation only: accounts and money are synthetic. Stops with an error at the first unexpected result.
set -euo pipefail

BASE="${SETTLE_URL:-http://localhost:8080}"
. "$(dirname "$0")/login.sh"
compose() { docker compose -f compose.yaml -f compose.instances.yaml "$@"; }
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

field() { sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\)\"\{0,1\}.*/\1/p"; }
fail() { echo "FAILED: $1" >&2; exit 1; }
balance() { curl -fsS --retry 5 --retry-all-errors "$BASE/accounts/$1" | field balance; }

pay() { # pay <file> <key> : repeats the request until it gets an answer, as a client should
  local status=000
  for _ in $(seq 50); do
    status="$(curl -sS -m 5 -o "$WORK/$1" -D "$WORK/$1.headers" -w '%{http_code}' -X POST "$BASE/payments" \
      -H "Idempotency-Key: $2" -H 'Content-Type: application/json' \
      -d "{\"payerAccountId\":$ALICE,\"amount\":\"1.00\",\"currency\":\"ZAR\",\"beneficiary\":{\"bankCode\":\"SIMA\",\"accountNumber\":\"B-100\",\"name\":\"Bob\"}}" 2> /dev/null || true)"
    [ "$status" = 202 ] && return 0
    sleep 0.2
  done
  return 1
}
instances_in() { { cat "$WORK"/$1*.headers 2> /dev/null || true; } | tr -d '\r' | sed -n 's/^X-Served-By: .*, //Ip; s/^X-Served-By: //Ip' | sort -u | wc -l; }

echo "== Waiting until both instances answer at $BASE"
for i in $(seq 120); do
  [ "$(curl -s -m 5 -o /dev/null -D "$WORK/health" -w '%{http_code}' "$BASE/actuator/health" || true)" != 200 ] \
    || mv "$WORK/health" "$WORK/ready-$i.headers"
  READY="$(instances_in ready-)"
  [ "$READY" = 2 ] && break
  sleep 1
done
[ "$READY" = 2 ] || fail "$READY of the two instances answered within two minutes"

ALICE="$(curl -fsS -X POST "$BASE/sim/accounts" -H 'Content-Type: application/json' -d '{"name":"Alice","currency":"ZAR"}' | field id)"
curl -fsS -X POST "$BASE/sim/accounts/$ALICE/deposits" -H 'Content-Type: application/json' -H "Idempotency-Key: deposit-$RANDOM-$RANDOM-$RANDOM" -d '{"amount":"100.00"}' > /dev/null

echo "== 1. The same request, ten times at once"
KEY="demo-$RANDOM-$RANDOM"
for i in $(seq 10); do pay "same-$i" "$KEY" & done; wait
[ "$(cat "$WORK"/same-? "$WORK"/same-10 | grep -o '"id":"[^"]*"' | sort -u | wc -l)" = 1 ] || fail "ten requests should give one payment"
echo "   $(instances_in same-) instances answered. All ten answers name the same payment, and Alice has R$(balance "$ALICE")."
[ "$(balance "$ALICE")" = 99.00 ] || fail "R1.00 should have left the account once"

echo "== 2. Twenty different payments while one instance is killed"
for i in $(seq 20); do
  pay "kill-$i" "$KEY-$i" &
  if [ "$i" = 10 ]; then compose kill settle-core > /dev/null 2>&1; echo "   killed the first instance"; fi
done; wait
[ "$(cat "$WORK"/kill-*[0-9] | grep -o '"id":"[^"]*"' | sort -u | wc -l)" = 20 ] || fail "every payment should have been taken"
[ "$(balance "$ALICE")" = 79.00 ] || fail "each of the twenty should have been taken once"
echo "   All twenty were taken once. Alice has R$(balance "$ALICE")."

echo "== 3. The other instance finishes what is left"
for i in $(seq 90); do
  LEFT="$(curl -fsS "$BASE/ops/unresolved-payments?olderThanSeconds=0" | grep -o '"paymentId"' | wc -l || true)"
  [ "$LEFT" = 0 ] && break
  sleep 1
done
[ "$LEFT" = 0 ] || fail "$LEFT payments are still in flight"
echo "   No payment is in flight any more."

compose start settle-core > /dev/null 2>&1
echo "== 4. Checking the books"
compose exec -T settle-core-2 java -jar /app/app.jar --check-invariants | tail -1
