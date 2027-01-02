#!/usr/bin/env bash
# Makes the simulated bank fail on purpose and shows how each payment ends, against a running
# stack (docker compose up). Takes about a minute and a half. Simulation only: accounts and money are synthetic.
set -euo pipefail

BASE="${SETTLE_URL:-http://localhost:8080}"
BANK_URL="${SIM_BANK_A_URL:-http://localhost:8090}"
. "$(dirname "$0")/login.sh"

json_field() { # json_field <field> : reads JSON on stdin, prints the value of a top-level field
  sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\)\"\{0,1\}.*/\1/p"
}

behave() { curl -fsS -o /dev/null -X PUT "$BANK_URL/admin/behaviour" -H 'Content-Type: application/json' -d "$1"; }

bank_balance() { curl -fsS "$BANK_URL/accounts/B-100" | json_field balanceMinorUnits; }

alice_balance() { curl -fsS "$BASE/accounts/$ALICE" | json_field balance; }

pay() { # pay <amount> : prints the payment id
  curl -fsS -X POST "$BASE/payments" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: demo-failure-$(date +%s)-$RANDOM" \
    -d "{\"payerAccountId\":$ALICE,\"beneficiary\":{\"bankCode\":\"SIMA\",\"accountNumber\":\"B-100\",\"name\":\"Carol\"},\"amount\":\"$1\",\"currency\":\"ZAR\"}" \
    | json_field id
}

watch_payment() { # watch_payment <payment id> : prints each state it is seen in until the outcome is final
  local state last=""
  for _ in $(seq 1 240); do
    state=$(curl -fsS "$BASE/payments/$1" | json_field state)
    if [ "$state" != "$last" ]; then echo "   $(date +%T) $state (Alice has R$(alice_balance))"; last="$state"; fi
    case "$state" in CLEARED|SETTLED|REVERSED) return ;; esac
    sleep 0.25
  done
  echo "   still $state after a minute"
}

wait_for_bank() { for _ in $(seq 1 60); do curl -fsS "$BANK_URL/actuator/health" >/dev/null 2>&1 && return; sleep 0.5; done; }

trap 'behave "{}" 2>/dev/null || true' EXIT

ALICE=$(curl -fsS -X POST "$BASE/sim/accounts" -H 'Content-Type: application/json' \
  -d '{"name":"Alice","currency":"ZAR"}' | json_field id)
curl -fsS -X POST "$BASE/sim/accounts/$ALICE/deposits" -H 'Content-Type: application/json' -H "Idempotency-Key: deposit-$RANDOM-$RANDOM-$RANDOM" -d '{"amount":"100.00"}'
behave '{}'
echo "== Alice (account $ALICE) starts with R$(alice_balance). Carol has $(bank_balance) cents at Simulated Bank A"

echo
echo "== 1. The bank credits Carol, but its answer never reaches Settle"
behave '{"instructionFault":"WITHHOLD_ACK","reportCopies":0}'
watch_payment "$(pay 10.00)"
echo "   Settle asked instead of guessing. Carol now has $(bank_balance) cents."

echo
echo "== 2. The first instruction is lost, then the network recovers"
behave '{"instructionFault":"LOSE"}'
PAYMENT=$(pay 15.00)
sleep 3
behave '{}'
watch_payment "$PAYMENT"
echo "   Settle sent the same instruction again. Carol now has $(bank_balance) cents."

echo
echo "== 3. Every instruction is lost (about 25 seconds: Settle waits until none can arrive any more)"
behave '{"instructionFault":"LOSE"}'
PAYMENT=$(pay 20.00)
sleep 5
echo "   What an operator sees meanwhile:"
curl -fsS "$BASE/ops/unresolved-payments?olderThanSeconds=0" | tr '{' '\n' | grep "$PAYMENT" | sed 's/^/   /'
watch_payment "$PAYMENT"
echo "   Alice was refunded once. Carol still has $(bank_balance) cents."
echo "   What Settle gave up sending:"
curl -fsS "$BASE/ops/dead-letters" | tr '{' '\n' | grep "$PAYMENT" | sed 's/^/   /'

echo
echo "== 4. The bank credits Carol and crashes before it can tell anyone"
behave '{"instructionFault":"CRASH_AFTER_PROCESSING"}'
PAYMENT=$(pay 30.00)
sleep 1
wait_for_bank
watch_payment "$PAYMENT"
echo "   The bank came back with its books. Carol has $(bank_balance) cents."
