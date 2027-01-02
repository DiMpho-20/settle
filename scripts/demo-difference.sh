#!/usr/bin/env bash
# Leaves one difference between Settle and the bank open, for the settlement page of the console.
# Needs short settlement cycles: SETTLE_CYCLE_LENGTH=20s docker compose up --build
# Takes up to a minute. Simulation only: accounts and money are synthetic.
set -euo pipefail

BASE="${SETTLE_URL:-http://localhost:8080}"
BANK_URL="${SIM_BANK_A_URL:-http://localhost:8090}"
. "$(dirname "$0")/login.sh"

field() { sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\)\"\{0,1\}.*/\1/p"; } # field <name> : reads one JSON object

behave() { curl -fsS -o /dev/null -X PUT "$BANK_URL/admin/behaviour" -H 'Content-Type: application/json' -d "$1"; }

pay() { # pay <amount> : prints the payment id
  curl -fsS -X POST "$BASE/payments" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: demo-difference-$(date +%s)-$RANDOM" \
    -d "{\"payerAccountId\":$PAYER,\"beneficiary\":{\"bankCode\":\"SIMA\",\"accountNumber\":\"B-100\",\"name\":\"Carol\"},\"amount\":\"$1\",\"currency\":\"ZAR\"}" \
    | field id
}

differing() { # the ids of open differences in an amount
  curl -fsS "$BASE/ops/reconciliation-exceptions" | sed 's/},{/}\n{/g' | grep AMOUNT_MISMATCH | grep -o '"id":[0-9]*' || true
}

trap 'behave "{}" 2>/dev/null || true' EXIT

PAYER=$(curl -fsS -X POST "$BASE/sim/accounts" -H 'Content-Type: application/json' \
  -d '{"name":"Alice","currency":"ZAR"}' | field id)
curl -fsS -X POST "$BASE/sim/accounts/$PAYER/deposits" -H 'Content-Type: application/json' -H "Idempotency-Key: deposit-$RANDOM-$RANDOM-$RANDOM" -d '{"amount":"500.00"}'

echo "The bank writes one cent too much for the first payment of its next statement."
BEFORE=$(differing)
behave '{"statementFault":"WRONG_AMOUNT"}'
pay 40.00 >/dev/null
pay 125.50 >/dev/null
pay 210.00 >/dev/null

echo "Waiting for the cut-off and the bank's statement ..."
for _ in $(seq 1 120); do
  # It need not be one of these three, if the bank booked another payment in the same cycle before.
  if [ "$(differing)" != "$BEFORE" ]; then
    echo "A payment differs. Open $BASE/console/settlement.html"
    exit 0
  fi
  sleep 0.5
done
echo "No difference was raised. Was the stack started with SETTLE_CYCLE_LENGTH=20s?"
exit 1
