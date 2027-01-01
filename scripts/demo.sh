#!/usr/bin/env bash
# Demonstrates idempotent on-us payments, then off-us payments through the switch to the
# simulated bank, against a running Settle (docker compose up).
# Simulation only: accounts and money are synthetic.
# Stops with an error at the first status, state or balance that is not the expected one.
set -euo pipefail

BASE="${SETTLE_URL:-http://localhost:8080}"

# A deployed Settle asks for the operator login: SETTLE_USER=... SETTLE_PASSWORD=... ./scripts/demo.sh
if [ -n "${SETTLE_USER:-}" ]; then
  curl() { command curl -u "$SETTLE_USER:${SETTLE_PASSWORD:?set SETTLE_PASSWORD as well}" "$@"; }
fi

json_field() { # json_field <field> : reads JSON on stdin, prints the value of a top-level field
  sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\)\"\{0,1\}.*/\1/p"
}

open_account() {
  curl -fsS -X POST "$BASE/sim/accounts" -H 'Content-Type: application/json' \
    -d "{\"name\":\"$1\",\"currency\":\"ZAR\"}" | json_field id
}

deposit() {
  curl -fsS -X POST "$BASE/sim/accounts/$1/deposits" -H 'Content-Type: application/json' -H "Idempotency-Key: deposit-$RANDOM-$RANDOM-$RANDOM" -d "{\"amount\":\"$2\"}"
}

balance() {
  curl -fsS "$BASE/accounts/$1" | json_field balance
}

expect() { # expect <what> <expected> <actual>
  if [ "$2" != "$3" ]; then
    echo "FAILED: $1 should be '$2' but is '$3'" >&2
    exit 1
  fi
}

body() { json_field "$1" < /tmp/settle-demo-body; }

pay() { # pay <key> <payer> <payee> <amount>
  curl -sS -o /tmp/settle-demo-body -D /tmp/settle-demo-headers -w '%{http_code}' -X POST "$BASE/payments" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: $1" \
    -d "{\"payerAccountId\":$2,\"payeeAccountId\":$3,\"amount\":\"$4\",\"currency\":\"ZAR\"}"
}

pay_off_us() { # pay_off_us <key> <payer> <bank> <account> <amount>
  curl -sS -o /tmp/settle-demo-body -w '%{http_code}' -X POST "$BASE/payments" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: $1" \
    -d "{\"payerAccountId\":$2,\"beneficiary\":{\"bankCode\":\"$3\",\"accountNumber\":\"$4\",\"name\":\"Carol\"},\"amount\":\"$5\",\"currency\":\"ZAR\"}"
}

payment_state() { curl -fsS "$BASE/payments/$1" | json_field state; }

wait_final() { # wait_final <payment id> : prints the state once it is CLEARED or REVERSED
  local state
  for _ in $(seq 1 120); do
    state=$(payment_state "$1")
    case "$state" in CLEARED|SETTLED|REVERSED) echo "$state"; return ;; esac
    sleep 0.5
  done
  echo "$state"
  echo "   No outcome after a minute: is sim-bank-a running?" >&2
}

replayed() { grep -i '^Idempotent-Replayed' /tmp/settle-demo-headers | tr -d '\r' | awk '{print $2}'; }

echo "== Waiting for Settle at $BASE"
READY=no
for _ in $(seq 1 60); do
  if curl -fsS "$BASE/actuator/health" >/dev/null 2>&1; then READY=yes; break; fi
  sleep 1
done
expect "Settle is ready" yes "$READY"

ALICE=$(open_account Alice)
BOB=$(open_account Bob)
deposit "$ALICE" "500.00"
expect "Alice's balance" 500.00 "$(balance "$ALICE")"
echo "== Alice (account $ALICE) starts with R$(balance "$ALICE"), Bob (account $BOB) with R$(balance "$BOB")"

KEY="demo-$(date +%s)"
echo
echo "== 1. Alice pays Bob R120.00 with Idempotency-Key $KEY"
STATUS=$(pay "$KEY" "$ALICE" "$BOB" "120.00")
echo "   HTTP $STATUS, replayed=$(replayed), state=$(body state)"
expect "HTTP status" 201 "$STATUS"
expect "Idempotent-Replayed" false "$(replayed)"
expect "state" COMPLETED "$(body state)"
FIRST=$(body id)

echo "== 2. The client times out and retries the exact same request"
STATUS=$(pay "$KEY" "$ALICE" "$BOB" "120.00")
echo "   HTTP $STATUS, replayed=$(replayed), same payment id: $(body id)"
expect "HTTP status" 201 "$STATUS"
expect "Idempotent-Replayed" true "$(replayed)"
expect "payment id" "$FIRST" "$(body id)"

echo "== 3. A buggy client reuses the key for a different amount"
STATUS=$(pay "$KEY" "$ALICE" "$BOB" "999.00")
echo "   HTTP $STATUS (rejected, nothing processed)"
expect "HTTP status" 422 "$STATUS"

echo "== 4. Alice tries to pay more than she has, with a new key"
STATUS=$(pay "demo-overdraw-$(date +%s)" "$ALICE" "$BOB" "1000.00")
echo "   HTTP $STATUS, state=$(body state), reason=$(body rejectionReason)"
expect "HTTP status" 201 "$STATUS"
expect "state" REJECTED "$(body state)"
expect "reason" INSUFFICIENT_FUNDS "$(body rejectionReason)"

echo
echo "== Balances: Alice R$(balance "$ALICE"), Bob R$(balance "$BOB")"
expect "Alice's balance" 380.00 "$(balance "$ALICE")"
expect "Bob's balance" 120.00 "$(balance "$BOB")"
echo "   Money moved exactly once despite the retry."

echo
echo "== 5. Alice pays R50.00 to Carol, account B-100 at Simulated Bank A (off-us)"
STATUS=$(pay_off_us "demo-offus-$(date +%s)" "$ALICE" SIMA B-100 "50.00")
PAYMENT=$(body id)
echo "   HTTP $STATUS, state=$(body state): Alice's money is in transit"
expect "HTTP status" 202 "$STATUS"
expect "state" ACCEPTED "$(body state)"
echo "   Settle routes the instruction; the bank answers about a second later..."
FINAL=$(wait_final "$PAYMENT")
echo "   final state: $FINAL, Alice now has R$(balance "$ALICE")"
[ "$FINAL" = SETTLED ] || expect "final state" CLEARED "$FINAL" # SETTLED if a cycle ended just then
expect "Alice's balance" 330.00 "$(balance "$ALICE")"

echo "== 6. Alice pays R30.00 to an account Simulated Bank A does not have"
STATUS=$(pay_off_us "demo-offus-bad-$(date +%s)" "$ALICE" SIMA NO-SUCH-ACCOUNT "30.00")
PAYMENT=$(body id)
echo "   HTTP $STATUS, state=$(body state)"
expect "HTTP status" 202 "$STATUS"
FINAL=$(wait_final "$PAYMENT")
echo "   final state: $FINAL, reason=$(curl -fsS "$BASE/payments/$PAYMENT" | json_field rejectionReason)"
echo "   The bank rejected it, so the R30.00 came back: Alice has R$(balance "$ALICE")"
expect "final state" REVERSED "$FINAL"
expect "Alice's balance" 330.00 "$(balance "$ALICE")"

echo
echo "== Everything was as expected."
