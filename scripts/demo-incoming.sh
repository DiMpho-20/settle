#!/usr/bin/env bash
# Shows another bank paying a customer of Settle, and what can go wrong with it, against docker compose up.
# Simulation only: accounts and money are synthetic. Stops with an error at the first unexpected result.
set -euo pipefail

BASE="${SETTLE_URL:-http://localhost:8080}"
BANK="${BANK:-SIMA}"
BANK_URL="${SIM_URL:-http://localhost:8090}"
. "$(dirname "$0")/login.sh"

field() { sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\)\"\{0,1\}.*/\1/p"; }
fail() { echo "FAILED: $1" >&2; exit 1; }
json() { curl -fsS -X POST "$BASE$1" -H 'Content-Type: application/json' -d "$2"; }
balance() { curl -fsS --retry 5 --retry-all-errors "$BASE/accounts/$ID" | field balance; }

send() { # send <extra json> : makes the bank send R10.00 and prints the message id
  json "/sim/banks/$BANK/payments" "{\"creditorAccount\":\"$CODE\",\"amount\":\"10.00\",\"debtorName\":\"Lerato\"${1:+,$1}}" | field messageId
}
outcome() { # outcome <message id> : what the bank knows once it has an answer
  local state
  for _ in $(seq 300); do
    state="$(curl -fsS "$BASE/sim/banks/$BANK/payments/$1" 2> /dev/null | field state || true)"
    [ -n "$state" ] && [ "$state" != SENT ] && { echo "$state"; return 0; }
    sleep 0.3
  done
  echo "NO ANSWER"
}
expect() { # expect <what> <actual> <expected>
  [ "$2" = "$3" ] || fail "$1: expected $3, got $2"
}

ACCOUNT="$(json /sim/accounts '{"name":"Sipho","currency":"ZAR"}')"
ID="$(echo "$ACCOUNT" | field id)"
CODE="$(echo "$ACCOUNT" | field code)"

echo "== 1. $BANK pays Sipho R10.00"
expect "the payment" "$(outcome "$(send)")" CREDITED
expect "Sipho's balance" "$(balance)" 10.00
echo "   Credited. Sipho has R$(balance)."

echo "== 2. The bank sends one message five times at once, and loses the first three answers"
expect "the payment" "$(outcome "$(send '"copies":5,"answersLost":3')")" CREDITED
expect "Sipho's balance" "$(balance)" 20.00
echo "   Credited once. Sipho has R$(balance)."

echo "== 3. The bank asks for the same payment in a new message"
REFERENCE="demo-$RANDOM-$RANDOM"
expect "the first message" "$(outcome "$(send "\"endToEndId\":\"$REFERENCE\"")")" CREDITED
expect "the second message" "$(outcome "$(send "\"endToEndId\":\"$REFERENCE\"")")" REJECTED
expect "Sipho's balance" "$(balance)" 30.00
echo "   The second message was turned away as a duplicate. Sipho has R$(balance)."

echo "== 4. The message arrives after it expired"
expect "the payment" "$(outcome "$(send '"lifetimeMillis":0')")" REJECTED
expect "Sipho's balance" "$(balance)" 30.00
echo "   Turned away. The money stays with the bank's customer."

if [ -z "${SKIP_OUTAGE:-}" ]; then
  echo "== 5. Settle is down when the bank sends, and comes back"
  # The bank is asked directly, because Settle cannot pass it on.
  docker compose stop settle-core > /dev/null 2>&1
  MESSAGE="$(curl -fsS -X POST "$BANK_URL/payments" -H 'Content-Type: application/json' \
    -d "{\"creditorAccount\":\"$CODE\",\"amount\":\"10.00\",\"lifetimeMillis\":300000}" | field messageId)"
  sleep 3
  docker compose start settle-core > /dev/null 2>&1
  expect "the payment" "$(outcome "$MESSAGE")" CREDITED
  expect "Sipho's balance" "$(balance)" 40.00
  echo "   The bank kept trying, and it was credited once. Sipho has R$(balance)."
fi

echo "== 6. Checking the books"
VIOLATIONS="$(curl -fsS "$BASE/ops/invariants")"
echo "$VIOLATIONS" | grep -q '"violations":\[\]' || fail "the books are wrong: $VIOLATIONS"
echo "   No violation."
