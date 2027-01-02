# For the other scripts: . "$(dirname "$0")/login.sh"
#
# A Settle with its login on asks for the operator, and its simulated banks for the token they share with
# Settle. With these set, every request of a script carries what its receiver asks for:
#
#   SETTLE_USER=operator SETTLE_PASSWORD=... SETTLE_PARTICIPANT_TOKEN=... ./scripts/demo-failures.sh
#
# Without them nothing is added, as for a stack without a login.

if [ -n "${SETTLE_USER:-}" ]; then
  : "${SETTLE_PASSWORD:?set SETTLE_PASSWORD as well}"
fi

# The password and the token go through a file descriptor, so that the list of processes does not show them.
quoted() { printf '%s' "$1" | sed 's/[\\"]/\\&/g'; }
curl() {
  local argument bank=no
  for argument in "$@"; do
    case "$argument" in "${BANK_URL:-http://localhost:8090}"/*) bank=yes ;; esac
  done
  if [ "$bank" = yes ] && [ -n "${SETTLE_PARTICIPANT_TOKEN:-}" ]; then
    command curl -K <(printf 'header = "Settle-Participant-Token: %s"\n' "$(quoted "$SETTLE_PARTICIPANT_TOKEN")") "$@"
  elif [ "$bank" = no ] && [ -n "${SETTLE_USER:-}" ]; then
    command curl -K <(printf 'user = "%s:%s"\n' "$(quoted "$SETTLE_USER")" "$(quoted "$SETTLE_PASSWORD")") "$@"
  else
    command curl "$@"
  fi
}
