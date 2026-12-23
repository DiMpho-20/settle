#!/usr/bin/env bash
# Demonstrates idempotent on-us payments, then off-us payments through the switch to the
# simulated bank, against a running Settle (docker compose up).
# Simulation only: accounts and money are synthetic.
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
  curl -fsS -X POST "$BASE/sim/accounts/$1/deposits" -H 'Content-Type: application/json' -d "{\"amount\":\"$2\"}"
}

balance() {
  curl -fsS "$BASE/accounts/$1" | json_field balance
}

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
  for _ in $(seq 1 30); do
    state=$(payment_state "$1")
    case "$state" in CLEARED|SETTLED|REVERSED) echo "$state"; return ;; esac
    sleep 0.5
  done
  echo "$state (still waiting: is sim-bank-a running?)"
}

replayed() { grep -i '^Idempotent-Replayed' /tmp/settle-demo-headers | tr -d '\r' | awk '{print $2}'; }

echo "== Waiting for Settle at $BASE"
for _ in $(seq 1 60); do curl -fsS "$BASE/actuator/health" >/dev/null 2>&1 && break; sleep 1; done

ALICE=$(open_account Alice)
BOB=$(open_account Bob)
deposit "$ALICE" "500.00"
echo "== Alice (account $ALICE) starts with R$(balance "$ALICE"), Bob (account $BOB) with R$(balance "$BOB")"

KEY="demo-$(date +%s)"
echo
echo "== 1. Alice pays Bob R120.00 with Idempotency-Key $KEY"
STATUS=$(pay "$KEY" "$ALICE" "$BOB" "120.00")
echo "   HTTP $STATUS, replayed=$(replayed), state=$(json_field state < /tmp/settle-demo-body)"

echo "== 2. The client times out and retries the exact same request"
STATUS=$(pay "$KEY" "$ALICE" "$BOB" "120.00")
echo "   HTTP $STATUS, replayed=$(replayed), same payment id: $(json_field id < /tmp/settle-demo-body)"

echo "== 3. A buggy client reuses the key for a different amount"
STATUS=$(pay "$KEY" "$ALICE" "$BOB" "999.00")
echo "   HTTP $STATUS (rejected, nothing processed)"

echo "== 4. Alice tries to pay more than she has, with a new key"
STATUS=$(pay "demo-overdraw-$(date +%s)" "$ALICE" "$BOB" "1000.00")
echo "   HTTP $STATUS, state=$(json_field state < /tmp/settle-demo-body), reason=$(json_field rejectionReason < /tmp/settle-demo-body)"

echo
echo "== Balances: Alice R$(balance "$ALICE"), Bob R$(balance "$BOB")"
echo "   Money moved exactly once despite the retry."

echo
echo "== 5. Alice pays R50.00 to Carol, account B-100 at Simulated Bank A (off-us)"
STATUS=$(pay_off_us "demo-offus-$(date +%s)" "$ALICE" SIMA B-100 "50.00")
PAYMENT=$(json_field id < /tmp/settle-demo-body)
echo "   HTTP $STATUS, state=$(json_field state < /tmp/settle-demo-body): Alice's money is in transit"
echo "   Settle routes the instruction; the bank answers about a second later..."
echo "   final state: $(wait_final "$PAYMENT"), Alice now has R$(balance "$ALICE")"

echo "== 6. Alice pays R30.00 to an account Simulated Bank A does not have"
STATUS=$(pay_off_us "demo-offus-bad-$(date +%s)" "$ALICE" SIMA NO-SUCH-ACCOUNT "30.00")
PAYMENT=$(json_field id < /tmp/settle-demo-body)
echo "   HTTP $STATUS, state=$(json_field state < /tmp/settle-demo-body)"
FINAL=$(wait_final "$PAYMENT")
echo "   final state: $FINAL, reason=$(curl -fsS "$BASE/payments/$PAYMENT" | json_field rejectionReason)"
echo "   The bank rejected it, so the R30.00 came back: Alice has R$(balance "$ALICE")"
