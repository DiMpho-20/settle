#!/usr/bin/env bash
# Settles payments with the simulated bank and compares its statement with Settle's records, against
# a stack with short settlement cycles: SETTLE_CYCLE_LENGTH=20s docker compose up --build
# Takes about a minute and a half. Simulation only: accounts and money are synthetic.
set -euo pipefail

BASE="${SETTLE_URL:-http://localhost:8080}"
BANK_URL="${SIM_BANK_A_URL:-http://localhost:8090}"
. "$(dirname "$0")/login.sh"

json_field() { # json_field <field> : reads JSON on stdin, prints the value of a top-level field
  sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\)\"\{0,1\}.*/\1/p"
}

behave() { curl -fsS -o /dev/null -X PUT "$BANK_URL/admin/behaviour" -H 'Content-Type: application/json' -d "$1"; }

pay() { # pay <amount> : prints the payment id
  curl -fsS -X POST "$BASE/payments" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: demo-settlement-$(date +%s)-$RANDOM" \
    -d "{\"payerAccountId\":$ALICE,\"beneficiary\":{\"bankCode\":\"SIMA\",\"accountNumber\":\"B-100\",\"name\":\"Carol\"},\"amount\":\"$1\",\"currency\":\"ZAR\"}" \
    | json_field id
}

wait_for_state() { # wait_for_state <payment id> <state> : SETTLED also ends a wait for CLEARED
  local state
  for _ in $(seq 1 180); do
    state=$(curl -fsS "$BASE/payments/$1" | json_field state)
    if [ "$state" = "$2" ] || [ "$state" = SETTLED ]; then echo "   $(date +%T) $1 is $state"; return; fi
    sleep 0.5
  done
  echo "   $1 is still $state. Was the stack started with SETTLE_CYCLE_LENGTH=20s?"
  exit 1
}

exceptions() { curl -fsS "$BASE/ops/reconciliation-exceptions" | sed 's/},{/}\n{/g'; }

trap 'behave "{}" 2>/dev/null || true' EXIT

ALICE=$(curl -fsS -X POST "$BASE/sim/accounts" -H 'Content-Type: application/json' \
  -d '{"name":"Alice","currency":"ZAR"}' | json_field id)
curl -fsS -X POST "$BASE/sim/accounts/$ALICE/deposits" -H 'Content-Type: application/json' -H "Idempotency-Key: deposit-$RANDOM-$RANDOM-$RANDOM" -d '{"amount":"100.00"}'
behave '{}'

echo "== 1. Two payments clear, so Settle owes the bank for both"
FIRST=$(pay 10.00)
SECOND=$(pay 15.00)
wait_for_state "$FIRST" CLEARED
wait_for_state "$SECOND" CLEARED

echo
echo "== 2. At the cut-off one entry pays the bank for all of them"
wait_for_state "$FIRST" SETTLED
wait_for_state "$SECOND" SETTLED
echo "   Settlement cycles with payments, newest first (net is what each side receives):"
curl -fsS "$BASE/ops/settlement-cycles" | sed 's/},{"id"/}\n{"id"/g' | grep '"payments"' | head -2 | sed 's/^/   /'

echo
echo "== 3. The bank's next statement has a wrong amount (Settle asks for it after the cut-off)"
behave '{"statementFault":"WRONG_AMOUNT"}'
WRONG=$(pay 20.00)
wait_for_state "$WRONG" SETTLED
for _ in $(seq 1 60); do exceptions | grep -q "$WRONG" && break; sleep 0.5; done
EXCEPTION=$(exceptions | grep "$WRONG")
echo "   Raised for a person, with the reason. The ledger is not touched:"
echo "   $EXCEPTION"

echo
echo "== 4. An operator settles it with the bank and closes the exception"
ID=$(echo "$EXCEPTION" | sed -n 's/^\[\{0,1\}{"id":\([0-9]*\).*/\1/p')
# With a login, the name on the record is the login's.
NAME='"operator":"thandi",'
[ -z "${SETTLE_USER:-}" ] || NAME=''
curl -fsS -X POST "$BASE/ops/reconciliation-exceptions/$ID/resolution" -H 'Content-Type: application/json' \
  -d "{$NAME\"reason\":\"the bank confirmed a typing error\"}" | sed 's/^/   /'
echo
