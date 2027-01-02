#!/usr/bin/env python3
"""Takes one safeguard at a time out of a copy of the code and requires that a test fails.

Coverage says that a line ran, not that a test would notice its absence. Each entry below removes
or reverses one protection of the money. The tests named with it must pass on the unchanged code
and fail without the protection. A change that no longer fits the code is an error, so the list has
to be kept up to date.

    scripts/check-safeguards.py            all of them, about 15 minutes
    scripts/check-safeguards.py outbox     only the ones whose name contains "outbox"
    scripts/check-safeguards.py --list     only whether each still fits the code, without running a test

Needs Docker, as the tests do. The working copy is not touched.
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
CORE = "settle-core/src/main/java/dev/settle/core/"
MIGRATIONS = "settle-core/src/main/resources/db/migration/"

# name, file, text to replace, replacement, tests that must notice
SAFEGUARDS = [
    ("balances are read without locking the rows", CORE + "ledger/LedgerRepository.java",
     "                         ORDER BY b.account_id\n                           FOR UPDATE OF b\n",
     "                         ORDER BY b.account_id\n",
     "HotAccountConcurrencyTest,LedgerTest"),
    ("the ledger does not check the floor of an account", CORE + "ledger/LedgerRepository.java",
     "return holderFloor == null || ", "return true || holderFloor == null || ",
     "PaymentServiceTest,OffUsAcceptanceTest,LedgerTest"),
    ("the database accepts entries that do not balance", MIGRATIONS + "V3__ledger_integrity.sql",
     "IF total <> 0 THEN", "IF false THEN", "BalancedEntryConstraintTest,LedgerSchemaTest"),
    ("a used idempotency key is not compared with the request", CORE + "idempotency/IdempotencyService.java",
     "if (!same) {", "if (false) {", "IdempotencyApiTest"),
    ("a request is not claimed before its work", CORE + "idempotency/IdempotencyService.java",
     "if (!claim(scope, key, fingerprint)) {", "if (!claim(scope, key, fingerprint) && false) {",
     "IdempotencyApiTest,ConcurrentDuplicateRequestTest"),
    ("two relays can claim the same outbox event", CORE + "outbox/Outbox.java",
     "SET attempts = attempts + 1, next_attempt_at = :lease", "SET attempts = attempts + 1, next_attempt_at = LEAST(:now, CAST(:lease AS timestamptz))",
     "DeliveryRetryTest,CrashBetweenStepsTest"),
    ("a relay whose outbox claim ran out can still finish it", CORE + "outbox/Outbox.java",
     "                         WHERE id = ? AND status = 'PENDING' AND attempts = ?\n                        \"\"\")\n                .params(status.name()",
     "                         WHERE id = ? AND status = 'PENDING' AND attempts >= 0 * ?\n                        \"\"\")\n                .params(status.name()",
     "DeliveryRetryTest"),
    ("a payment is refunded before its instruction expired", CORE + "payments/PaymentResolver.java",
     "if (conclusive.isEmpty() || askedAt.isBefore(conclusive.get())) {", "if (conclusive.isEmpty()) {",
     "UnknownOutcomeTest"),
    ("a bank that had the payment can deny it", CORE + "payments/PaymentResolver.java",
     "if (paymentSwitch.wasReceived(paymentId)) {", "if (false) {", "UnknownOutcomeTest"),
    ("an operator can refund while the instruction can arrive", CORE + "payments/PaymentRepairs.java",
     "if (settled.isPresent() && clock.instant().isBefore(settled.get())) {", "if (false) {",
     "DeliveryRetryTest,UnknownOutcomeTest,ConsoleApiTest"),
    ("a report for another payment is applied", CORE + "payments/StatusReportHandler.java",
     "if (!report.originalEndToEndId().equals(paymentId.toString())) {", "if (false) {", "StatusReportTest"),
    ("a report is not recorded with the payment it changed", CORE + "payments/StatusReportHandler.java",
     "        record(report, participantCode, payload, paymentId, Outcome.APPLIED, null, null);\n", "",
     "StatusReportTest"),
    ("a cycle can settle before its cut-off", CORE + "settlement/Settlement.java",
     "if (now.isBefore(cycle.closesAt())) {", "if (false) {", "SettlementTest"),
    ("a settled cycle is settled again", CORE + "settlement/Settlement.java",
     "if (cycle.settled()) {\n                return new Closed", "if (false) {\n                return new Closed", "SettlementTest"),
    ("two instances settle a cycle at the same time", CORE + "settlement/Settlement.java",
     "if (cycle.settled()) {\n            return cycle;", "if (false) {\n            return cycle;", "SettlementTest,CentralBankTest"),
    ("failed logins are never slowed down", CORE + "security/LoginThrottle.java",
     "if (attempts == null || attempts.failures < FREE_ATTEMPTS) {", "if (true) {",
     "LoginThrottleTest,OperatorLoginTest"),
    ("guesses sent at the same moment are all looked at", CORE + "security/LoginThrottle.java",
     "if (attempts.running < attempts.places()) {", "if (true) {", "LoginThrottleTest,OperatorLoginTest"),
    ("money can be put on one of Settle's own accounts", CORE + "simulation/SyntheticMoney.java",
     "        PaymentService.requireCustomerAccount(account);\n", "", "DepositApiTest"),
    ("a deposit sent twice is credited twice", CORE + "api/SimulationController.java",
     "idempotency.execute(DEPOSIT_SCOPE, key,", "idempotency.execute(DEPOSIT_SCOPE, java.util.UUID.randomUUID().toString(),", "DepositApiTest"),
    ("the application's role can write a balance", MIGRATIONS + "V31__balances_and_first_states_protected.sql",
     "REVOKE INSERT, UPDATE ON account_balance FROM settle_app;", "", "BalanceProtectionTest"),
    ("a balance can be changed without a posting", MIGRATIONS + "V31__balances_and_first_states_protected.sql",
     "IF pg_trigger_depth() < 2 THEN", "IF false THEN", "BalanceProtectionTest"),
    ("a payment can be created in a final state", MIGRATIONS + "V31__balances_and_first_states_protected.sql",
     "IF NEW.state <> 'RECEIVED' OR", "IF false AND NEW.state <> 'RECEIVED' AND", "BalanceProtectionTest"),
    ("a guest may read every endpoint", CORE + "security/WebSecurity.java",
     ".anyRequest().hasRole(ROLE))", ".anyRequest().hasAnyRole(mayRead))", "GuestAccessTest"),
    ("a guest sees who the customers are", CORE + "security/Guests.java",
     "return caller != null && !has(", "return false && caller != null && !has(", "GuestAccessTest"),
    ("an instruction is written for a payment that was refunded", MIGRATIONS + "V22__several_instances.sql",
     "IF current_state <> 'ACCEPTED' THEN", "IF false THEN", "DeliveryRetryTest"),
    ("an incoming payment is credited after it expired", CORE + "incoming/ReceiveInstruction.java",
     "if (instruction.expiredAt(clock.instant())) {", "if (false) {", "ReceiveInstructionTest"),
    ("a bank hears never received while its payment is being credited", CORE + "incoming/ReceiveInstruction.java",
     "            payments.lockMessage(participantCode, messageId);\n", "", "ReceiveInstructionTest"),
    ("a bank's reference is credited in a second message", MIGRATIONS + "V23__incoming_payments.sql",
     "CREATE UNIQUE INDEX incoming_payment_reference_once", "CREATE INDEX incoming_payment_reference_once",
     "ReceiveInstructionTest,IncomingPaymentRowProtectionTest"),
    ("other content under a used message id gets the first answer", CORE + "incoming/ReceiveInstruction.java",
     "if (!payload.equals(stored.payload()) && !", "if (false && !", "ReceiveInstructionTest"),
    ("a bank can credit one of Settle's own accounts", CORE + "incoming/ReceiveInstruction.java",
     "return code.startsWith(PaymentService.CUSTOMER_ACCOUNT_PREFIX) ?", "return true ?", "ReceiveInstructionTest"),
    ("the amount of a credited incoming payment can be changed", MIGRATIONS + "V23__incoming_payments.sql",
     "IF NEW IS NOT DISTINCT FROM expected THEN", "IF true THEN", "IncomingPaymentRowProtectionTest"),
    ("a bank's secret opens the door of another bank", CORE + "paymentswitch/ParticipantTokens.java",
     "String expected = of(participantCode);", "String expected = own.containsValue(presented) ? presented : of(participantCode);", "ParticipantTokenTest,SeveralBanksTest"),
    ("a payment's amount can be changed later", MIGRATIONS + "V19__payment_rows_protected.sql",
     "BEFORE UPDATE", "BEFORE INSERT", "PaymentRowProtectionTest"),
    ("the lab crashes a bank that would forget what it paid", CORE + "simulation/FailureLab.java",
     "return keepsBooks ? Optional.empty()", "return true ? Optional.empty()", "FailureLabTest"),
    ("a guest can stop a bank", CORE + "simulation/FailureLab.java",
     "if (!mayStopTheBank) {", "if (false) {", "GuestAccessTest"),
    ("an address can send as many requests as it likes", CORE + "security/RequestLimitFilter.java",
     "if (admission.granted()) {", "if (true) {", "RequestLimitTest"),
    ("a guest pays from someone else's account", CORE + "security/GuestAccounts.java",
     "return !isGuest(request) || own(request).contains(account);", "return true;", "GuestAccessTest"),
    ("a customer reads the payments of others", CORE + "console/CustomerStatement.java",
     "WHERE p.payer_account_id = :account\n", "WHERE p.payer_account_id <> -:account\n", "CustomerAccountsTest"),
    ("a customer who sends another's key gets the other's answer", CORE + "api/MyAccountController.java",
     '"POST /me/payments " + me.id()', '"POST /me/payments "', "CustomerAccountsTest"),
    ("a job that fails every time is called healthy", CORE + "jobs/BackgroundJobsHealthIndicator.java",
     "if (job.isFailing() && ", "if (false && job.isFailing() && ", "BackgroundJobsTest"),
    ("passwords guessed at once when deleting an account are all looked at", CORE + "api/MyAccountController.java",
     "Duration pause = attempts.begin(from.getRemoteAddr());", "Duration pause = attempts.pauseFor(from.getRemoteAddr());", "SignUpLimitsTest"),
    ("an incoming payment is returned twice", MIGRATIONS + "V34__returned_incoming_payments.sql",
     "AND p.state NOT IN ('REJECTED', 'REVERSED')) THEN", "AND false) THEN", "ReturnIncomingTest"),
    ("an incoming payment is returned to somewhere else", MIGRATIONS + "V34__returned_incoming_payments.sql",
     "AND p.creditor_agent = original.participant_code AND p.creditor_account = original.debtor_account", "", "ReturnIncomingTest"),
    ("a cycle is settled that the central bank did not confirm", CORE + "settlement/Settlement.java",
     "if (closed.request() == null || !confirmed(cycleId, closed.request())) {", "if (closed.request() == null || !confirmed(cycleId, closed.request()) && false) {",
     "CentralBankTest"),
    ("the database accepts a settlement without a confirmation", MIGRATIONS + "V35__central_bank_confirms_settlement.sql",
     "IF NEW.journal_entry_id IS NOT NULL AND NOT EXISTS (", "IF false AND NOT EXISTS (", "CentralBankTest"),
    ("the central bank moves the money again when it is asked again", CORE + "settlement/Settlement.java",
     'return "settlement:" + cycleId;', 'return "settlement:" + cycleId + ":" + System.nanoTime();', "CentralBankTest"),
    ("a slow instance puts a payment into a cycle that is being settled", CORE + "settlement/SettlementCycles.java",
     "earliest = cycle.map(SettlementCycle::closesAt).orElse(earliest);", "", "CentralBankTest"),
    ("an instance goes by the clock of its machine", CORE + "db/DatabaseClock.java",
     "return reading == null ? machine.instant() :", "return true ? machine.instant() :", "DatabaseClockTest"),
]


def tests(copy, selection):
    """Runs the tests. Returns 'passed', 'failed' or 'broken' (did not get as far as a test result)."""
    maven = os.environ.get("MAVEN", "./mvnw")
    run = subprocess.run([maven, "-B", "-pl", "settle-core", "-am", "test", f"-Dtest={selection}",
                          "-Dsurefire.failIfNoSpecifiedTests=false"], cwd=copy, capture_output=True, text=True)
    totals = re.findall(r"^\[\w+\] +Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: \d+\s*$", run.stdout, re.M)
    if run.returncode == 0 and totals:
        return "passed", ""
    if totals and (int(totals[-1][1]) or int(totals[-1][2])):
        first = re.search(r"^\[ERROR\] +(\w+(?:\.\w+)?[.:].*)$", run.stdout, re.M)
        return "failed", first.group(1)[:150] if first else ""
    return "broken", run.stdout[-3000:] + run.stderr[-1000:]


def stale():
    """The safeguards whose code has changed, so that the nightly run could not take them out."""
    return [f"{name}: the code to change was found {found} times in {file}" for name, file, old, _, _ in SAFEGUARDS
            if (found := (REPOSITORY / file).read_text().count(old)) != 1]


def main():
    if sys.argv[1:] == ["--list"]:
        print("\n".join(name for name, *_ in SAFEGUARDS))
        sys.exit("\n".join(stale()) or 0)
    wanted = " ".join(sys.argv[1:]).lower()
    chosen = [s for s in SAFEGUARDS if wanted in s[0].lower()]
    if not chosen:
        sys.exit(f'No safeguard has "{wanted}" in its name.')
    problems = []
    with tempfile.TemporaryDirectory(prefix="settle-safeguards-") as directory:
        copy = Path(directory) / "settle"
        shutil.copytree(REPOSITORY, copy, ignore=shutil.ignore_patterns("target", ".git", "node_modules"))
        every = ",".join(sorted({t for s in chosen for t in s[4].split(",")}))
        result, output = tests(copy, every)
        print(f"{result:7} unchanged code", flush=True)
        if result != "passed":
            sys.exit(f"The tests must pass before anything is taken out.\n{output}")
        for name, file, old, new, selection in chosen:
            path = copy / file
            original = path.read_text()
            if original.count(old) != 1:
                problems.append(f"{name}: the code to change was found {original.count(old)} times in {file}")
                print(f"{'stale':7} {name}", flush=True)
                continue
            path.write_text(original.replace(old, new))
            result, output = tests(copy, selection)
            path.write_text(original)
            if result == "failed":
                print(f"noticed {name}\n        {output}", flush=True)
            else:
                problems.append(f"{name}: " + ("no test noticed" if result == "passed" else "the changed code did not run\n" + output))
                print(f"{'MISSED' if result == 'passed' else 'broken':7} {name}", flush=True)
    print(f"{len(chosen) - len(problems)} of {len(chosen)} safeguards are protected by a test.")
    if problems:
        sys.exit("\n".join(problems))


if __name__ == "__main__":
    main()
