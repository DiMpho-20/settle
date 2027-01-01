package dev.settle.core.invariants;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.PostgresTestcontainer;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Proves the checker detects violations. The database normally makes these states impossible,
 * so each test disables triggers inside a transaction on an owner connection
 * ({@code session_replication_role = replica}), plants a violation, runs the checker on the same
 * connection, and rolls everything back.
 */
@IntegrationTest
class InvariantCheckerTest {

    @Autowired
    InvariantChecker liveChecker;

    @Test
    void cleanDatabaseHasNoViolations() {
        assertThat(liveChecker.check()).isEmpty();
    }

    @Test
    void detectsUnbalancedEntry() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long a = account(jdbc, "ZAR");
            long b = account(jdbc, "ZAR");
            long entry = entry(jdbc, "ZAR");
            posting(jdbc, entry, a, 100, true);
            posting(jdbc, entry, b, -90, true);
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L1");
    }

    @Test
    void detectsSinglePostingEntry() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long a = account(jdbc, "ZAR");
            posting(jdbc, entry(jdbc, "ZAR"), a, 100, false);
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L1");
    }

    @Test
    void detectsCrossCurrencyPosting() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long zar = account(jdbc, "ZAR");
            long usd = account(jdbc, "USD");
            long entry = entry(jdbc, "ZAR");
            posting(jdbc, entry, zar, 100, true);
            posting(jdbc, entry, usd, -100, true);
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L2");
    }

    @Test
    void detectsStaleCachedBalance() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long a = account(jdbc, "ZAR");
            long b = account(jdbc, "ZAR");
            long entry = entry(jdbc, "ZAR");
            posting(jdbc, entry, a, 100, true);
            posting(jdbc, entry, b, -100, false); // balance of b not updated
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L4", "L5");
    }

    @Test
    void detectsBalanceBelowFloor() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long a = account(jdbc, "ZAR");
            long b = account(jdbc, "ZAR");
            jdbc.sql("UPDATE account_balance SET holder_floor = 0 WHERE account_id = ?").param(a).update();
            long entry = entry(jdbc, "ZAR");
            // Cached balance left alone (the CHECK constraint would block it), postings overdraw.
            posting(jdbc, entry, a, -100, false);
            posting(jdbc, entry, b, 100, false);
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L6");
    }

    @Test
    void detectsAccountWithoutBalanceRow() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> jdbc.sql("""
                INSERT INTO account (code, name, type, currency) VALUES (?, 'no balance', 'ASSET', 'ZAR')
                """).param("NB-" + UUID.randomUUID()).update());
        assertThat(violations).extracting(Violation::description).contains("account has no cached balance row");
    }

    @Test
    void detectsPaymentStateThatDoesNotMatchItsEntries() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long payer = account(jdbc, "ZAR");
            long transit = account(jdbc, "ZAR");
            UUID payment = payment(jdbc, "CLEARED", payer, transit, 100);
            paymentEntry(jdbc, payment, "PAYMENT_ACCEPTED", payer, transit, 100);
        });
        assertThat(violations).filteredOn(v -> v.invariantId().equals("P4"))
                .extracting(Violation::detail).anyMatch(d -> d.contains("is CLEARED with entries [PAYMENT_ACCEPTED]"));
    }

    @Test
    void detectsPaymentBothClearedAndReversed() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            jdbc.sql("DROP INDEX journal_entry_cleared_or_reversed").update(); // it refuses this state
            long payer = account(jdbc, "ZAR");
            long transit = account(jdbc, "ZAR");
            UUID payment = payment(jdbc, "CLEARED", payer, transit, 100);
            paymentEntry(jdbc, payment, "PAYMENT_ACCEPTED", payer, transit, 100);
            paymentEntry(jdbc, payment, "PAYMENT_CLEARED", transit, payer, 100);
            paymentEntry(jdbc, payment, "PAYMENT_REVERSED", transit, payer, 100);
        });
        assertThat(violations).extracting(Violation::description).contains("payment was both cleared and reversed");
    }

    @Test
    void detectsPaymentEntryWithTheWrongAmount() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long payer = account(jdbc, "ZAR");
            long payee = account(jdbc, "ZAR");
            UUID payment = payment(jdbc, "ACCEPTED", payer, payee, 100);
            paymentEntry(jdbc, payment, "PAYMENT_ACCEPTED", payer, payee, 99);
        });
        assertThat(violations).extracting(Violation::description)
                .contains("payment entry moves a different amount from the payment");
    }

    @Test
    void detectsMoneyThatWentToTheWrongAccount() throws Exception {
        assertThat(entryBetween("COMPLETED", "ON_US_TRANSFER", "payer", "payee")).isEmpty();
        assertThat(entryBetween("COMPLETED", "ON_US_TRANSFER", "payer", "other")).hasSize(1);
        assertThat(entryBetween("COMPLETED", "ON_US_TRANSFER", "other", "payee")).hasSize(1);
        assertThat(entryBetween("COMPLETED", "ON_US_TRANSFER", "payee", "payer")).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"ACCEPTED, PAYMENT_ACCEPTED, payer, IN-TRANSIT-ZAR", "CLEARED, PAYMENT_CLEARED, IN-TRANSIT-ZAR, DUE-TO-SIMA-ZAR",
            "REVERSED, PAYMENT_REVERSED, IN-TRANSIT-ZAR, payer"})
    void detectsMoneyThatWentToTheWrongAccountOnItsWayToAnotherBank(String state, String type, String debit, String credit)
            throws Exception {
        assertThat(entryBetween(state, type, debit, credit)).isEmpty();
        assertThat(entryBetween(state, type, debit, "other")).singleElement().asString()
                .contains(type, "expected " + (debit.equals("payer") ? "P-payer" : debit));
        assertThat(entryBetween(state, type, "other", credit)).hasSize(1);
    }

    @Test
    void detectsAnInTransitBalanceThatNoPaymentExplains() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long transit = named(jdbc, "IN-TRANSIT-XTS", "XTS");
            long entry = entry(jdbc, "XTS");
            posting(jdbc, entry, account(jdbc, "XTS"), 50, true);
            posting(jdbc, entry, transit, -50, true);
        });
        assertThat(details(violations, "P4")).containsExactly("IN-TRANSIT-XTS: ledger 50, payments 0");
    }

    @Test
    void detectsASettlementPaidFromTheWrongAccount() throws Exception {
        for (boolean right : new boolean[] {true, false}) {
            List<Violation> violations = withPlantedState(jdbc -> {
                long payingAccount = named(jdbc, right ? "SETTLEMENT-XTS" : "CUST-NOT-OURS", "XTS");
                long entry = jdbc.sql("INSERT INTO journal_entry (entry_type, currency) VALUES ('SETTLEMENT', 'XTS') RETURNING id")
                        .query(Long.class).single();
                posting(jdbc, entry, named(jdbc, "DUE-TO-SIMA-XTS", "XTS"), 50, true);
                posting(jdbc, entry, payingAccount, -50, true);
            });
            assertThat(violations.stream().filter(v -> v.description().equals("settlement entry uses the wrong account"))
                    .map(Violation::detail)).hasSize(right ? 0 : 1).allMatch(d -> d.contains("CUST-NOT-OURS"));
        }
    }

    @Test
    void detectsEntryForAMissingPayment() throws Exception {
        List<Violation> violations = withPlantedState(jdbc ->
                paymentEntry(jdbc, UUID.randomUUID(), "ON_US_TRANSFER", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 5));
        assertThat(violations).extracting(Violation::description)
                .contains("ledger entry references a payment that does not exist");
    }

    @Test
    void detectsAnIllegalTransition() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            UUID payment = payment(jdbc, "REVERSED", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 100);
            log(jdbc, payment, null, "RECEIVED");
            log(jdbc, payment, "RECEIVED", "ACCEPTED");
            log(jdbc, payment, "ACCEPTED", "REVERSED"); // refunded without passing through UNKNOWN
        });
        assertThat(details(violations, "P3")).singleElement().asString().endsWith("ACCEPTED -> REVERSED");
    }

    @Test
    void detectsAGapInTheTransitionLog() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            UUID payment = payment(jdbc, "CLEARED", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 100);
            log(jdbc, payment, null, "RECEIVED");
            log(jdbc, payment, "RECEIVED", "ACCEPTED");
            log(jdbc, payment, "ROUTED", "CLEARED");
        });
        assertThat(details(violations, "P3")).singleElement().asString().endsWith("ACCEPTED followed by a move from ROUTED");
    }

    @Test
    void detectsAStateChangeMissingFromTheLog() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            UUID payment = payment(jdbc, "UNKNOWN", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 100);
            log(jdbc, payment, null, "RECEIVED");
            log(jdbc, payment, "RECEIVED", "ACCEPTED");
        });
        assertThat(details(violations, "P3")).singleElement().asString().endsWith("is UNKNOWN, log ends in ACCEPTED");
    }

    @Test
    void detectsAReversalBasedOnATimeoutAlone() throws Exception {
        assertThat(reversedAfter("TIMEOUT", "1 minute", false)).hasSize(1);
    }

    @Test
    void detectsAReversalWhileTheInstructionCouldStillArrive() throws Exception {
        assertThat(reversedAfter("NOT_RECEIVED", "-1 second", false)).hasSize(1);
    }

    @Test
    void detectsAReversalOfAnAcknowledgedInstructionTheBankLaterDenies() throws Exception {
        assertThat(reversedAfter("NOT_RECEIVED", "1 minute", true)).hasSize(1);
    }

    @Test
    void acceptsAReversalOnceTheInstructionCanNoLongerArrive() throws Exception {
        assertThat(reversedAfter("NOT_RECEIVED", "1 minute", false)).isEmpty();
    }

    @Test
    void detectsAnOutcomeThatContradictsItsEvidence() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            UUID payment = payment(jdbc, "REVERSED", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 100);
            jdbc.sql("""
                    INSERT INTO inbound_message (message_id, participant_code, message_type, payload, payment_id,
                                                 reported_status, outcome)
                    VALUES (?, 'SIMA', 'PaymentStatusReport', '{}', ?, 'ACSC', 'APPLIED')
                    """).params("RPT-" + UUID.randomUUID(), payment).update();
        });
        assertThat(details(violations, "P5")).hasSize(1);
    }

    @Test
    void detectsAnAcceptedPaymentThatNothingWillSend() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            UUID payment = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO payment (id, state, payer_account_id, creditor_agent, creditor_account, amount,
                                         currency, next_check_at)
                    VALUES (?, 'ACCEPTED', ?, 'SIMA', 'B-1', 100, 'ZAR', now())
                    """).params(payment, account(jdbc, "ZAR")).update();
        });
        assertThat(details(violations, "M1")).hasSize(1);
    }

    @Test
    void detectsAnInstructionForAPaymentThatWasRejected() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            UUID payment = payment(jdbc, "REJECTED", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 100);
            jdbc.sql("""
                    INSERT INTO payment_instruction (message_id, payment_id, participant_code, payload)
                    VALUES (?, ?, 'SIMA', '{}')
                    """).params(UUID.randomUUID(), payment).update();
        });
        assertThat(details(violations, "M1")).hasSize(1);
    }

    @Test
    void detectsTwoFinalReportsAppliedToOnePayment() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            UUID payment = payment(jdbc, "CLEARED", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 100);
            for (int i = 0; i < 2; i++) {
                jdbc.sql("""
                        INSERT INTO inbound_message (message_id, participant_code, message_type, payload, payment_id,
                                                     reported_status, outcome)
                        VALUES (?, 'SIMA', 'PaymentStatusReport', '{}', ?, 'ACSC', 'APPLIED')
                        """).params("RPT-" + UUID.randomUUID(), payment).update();
            }
        });
        assertThat(details(violations, "M2")).hasSize(1);
    }

    @Test
    void anOperatorsDecisionIsEvidenceOnlyForTheOutcomeTheyChose() throws Exception {
        assertThat(clearedByOperator("CLEAR")).isEmpty();
        assertThat(clearedByOperator("REVERSE")).hasSize(1);
    }

    @Test
    void detectsPositionsThatDoNotNetToZero() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            position(jdbc, cycle, "SIMA", 100);
            position(jdbc, cycle, "SETTLE", -99);
        });
        assertThat(details(violations, "S1")).contains("cycle " + lastCycle + ": sum 1");
    }

    @Test
    void detectsAPositionThatItsPaymentsDoNotExplain() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            offUsPayment(jdbc, "SETTLED", cycle, 70, "0 seconds");
            position(jdbc, cycle, "SIMA", 100);
            position(jdbc, cycle, "SETTLE", -100);
        });
        assertThat(details(violations, "S1")).containsExactly("cycle " + lastCycle + ", bank SIMA: position 100, payments 70");
    }

    @Test
    void detectsACycleSettledTwice() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            jdbc.sql("DROP INDEX journal_entry_one_per_settlement_cycle").update();
            for (int i = 0; i < 2; i++) {
                jdbc.sql("INSERT INTO journal_entry (entry_type, currency, reference) VALUES ('SETTLEMENT', 'XTS', ?)")
                        .param("settlement:" + cycle).update();
            }
        });
        assertThat(violations).extracting(Violation::description)
                .contains("settlement cycle has more than one settlement entry",
                        "settlement entry does not belong to a settled cycle");
    }

    @Test
    void detectsASettledCycleThatPaidNobody() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            offUsPayment(jdbc, "SETTLED", cycle, 100, "0 seconds");
            position(jdbc, cycle, "SIMA", 100);
            position(jdbc, cycle, "SETTLE", -100);
        });
        assertThat(details(violations, "S2")).containsExactly("cycle " + lastCycle + ", bank SIMA: position 100, posted 0");
    }

    @Test
    void detectsAnAmountOwedThatNoPaymentExplains() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long owed = account(jdbc, "XTS");
            jdbc.sql("UPDATE account SET code = 'DUE-TO-NOBODY-XTS' WHERE id = ?").param(owed).update();
            long entry = entry(jdbc, "XTS");
            posting(jdbc, entry, account(jdbc, "XTS"), 50, true);
            posting(jdbc, entry, owed, -50, true);
        });
        assertThat(details(violations, "S2")).containsExactly("DUE-TO-NOBODY-XTS: ledger 50, payments 0");
    }

    @Test
    void detectsAPaymentClearedOutsideItsCycle() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            // The cut-off itself is already the next cycle.
            offUsPayment(jdbc, "CLEARED", cycle(jdbc, "XTS", "OPEN"), 100, "1 hour");
        });
        assertThat(violations).extracting(Violation::description).contains("payment is outside the settlement cycle it was put in");
    }

    @Test
    void detectsAPaymentLeftOutOfItsSettledCycle() throws Exception {
        List<Violation> violations = withPlantedState(jdbc ->
                offUsPayment(jdbc, "CLEARED", cycle(jdbc, "XTS", "SETTLED"), 100, "0 seconds"));
        assertThat(details(violations, "S3")).singleElement().asString()
                .endsWith("is CLEARED, cycle " + lastCycle + " is SETTLED");
    }

    @Test
    void detectsAGapBetweenCycles() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            cycle(jdbc, "XTS", "OPEN");
            jdbc.sql("""
                    INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at)
                    VALUES ('XTS', now()::date, now() + interval '61 minutes', now() + interval '2 hours')
                    """).update();
        });
        assertThat(violations).extracting(Violation::description)
                .contains("settlement cycles of a currency overlap or leave a gap");
    }

    @Test
    void detectsALineAndAPaymentThatReconciliationSkipped() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            offUsPayment(jdbc, "SETTLED", cycle, 100, "0 seconds");
            long statement = jdbc.sql("""
                    INSERT INTO participant_statement (statement_id, participant_code, cycle_id, entry_count, total_amount, payload)
                    VALUES ('STM-PLANTED', 'SIMA', ?, 1, 100, '{}') RETURNING id
                    """).param(cycle).query(Long.class).single();
            jdbc.sql("""
                    INSERT INTO statement_line (statement_id, line_number, entry_reference, amount, booked_at)
                    VALUES (?, 1, 'E-1', 100, now())
                    """).param(statement).update();
        });
        assertThat(details(violations, "V3")).hasSize(2).allSatisfy(detail -> assertThat(detail).contains("STM-PLANTED"));
    }

    @Test
    void acceptsAnIncomingPaymentInEveryState() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            credited(jdbc, "CREDITED", cycle(jdbc, "XTS", "OPEN"), 100);
            UUID rejected = incoming(jdbc, "REJECTED", null, 100, null, null, "E-" + UUID.randomUUID());
            history(jdbc, rejected, "REJECTED");
        });
        assertThat(violations).isEmpty();
    }

    @Test
    void acceptsACycleThatNetsBothDirections() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            credited(jdbc, "SETTLED", cycle, 100);
            netted(jdbc, cycle, 100, 1);
            settlementEntry(jdbc, cycle, named(jdbc, "SETTLEMENT-XTS"), 100, named(jdbc, "DUE-FROM-SIMA-XTS"), -100);
        });
        assertThat(violations).isEmpty();
    }

    @Test
    void detectsAPositionThatLeavesOutWhatTheBankSent() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            credited(jdbc, "SETTLED", cycle, 100);
            netted(jdbc, cycle, 70, 1);
            settlementEntry(jdbc, cycle, named(jdbc, "SETTLEMENT-XTS"), 70, named(jdbc, "DUE-FROM-SIMA-XTS"), -70);
        });
        assertThat(details(violations, "S1")).containsExactly("cycle " + lastCycle + ", bank SIMA: position -70, payments -100");
        assertThat(details(violations, "S2")).containsExactly("DUE-FROM-SIMA-XTS: ledger 30, incoming payments 0");
    }

    @Test
    void detectsAPositionWithAWrongNumberOfPayments() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            credited(jdbc, "SETTLED", cycle, 100);
            netted(jdbc, cycle, 100, 2);
            settlementEntry(jdbc, cycle, named(jdbc, "SETTLEMENT-XTS"), 100, named(jdbc, "DUE-FROM-SIMA-XTS"), -100);
        });
        assertThat(violations).extracting(Violation::invariantId).containsExactly("S1");
    }

    @Test
    void detectsASettlementThatCreditsSomebodyElse() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            credited(jdbc, "SETTLED", cycle, 100);
            netted(jdbc, cycle, 100, 1);
            settlementEntry(jdbc, cycle, named(jdbc, "SETTLEMENT-XTS"), 100, account(jdbc, "XTS"), -100);
        });
        assertThat(details(violations, "S2")).anyMatch(d -> d.contains("expected an amount due from a bank"))
                .contains("cycle " + lastCycle + ", bank SIMA: position -100, posted 0");
    }

    @Test
    void detectsAReferenceCreditedTwice() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            jdbc.sql("DROP INDEX incoming_payment_reference_once").update();
            long cycle = cycle(jdbc, "XTS", "OPEN");
            for (int i = 0; i < 2; i++) {
                UUID payment = incoming(jdbc, "CREDITED", cycle, 100, account(jdbc, "XTS"), null, "E-SAME");
                enter(jdbc, payment, named(jdbc, "DUE-FROM-SIMA-XTS"), 100);
                history(jdbc, payment, "CREDITED");
            }
        });
        assertThat(violations).singleElement().satisfies(v -> {
            assertThat(v.invariantId()).isEqualTo("I1");
            assertThat(v.detail()).isEqualTo("SIMA E-SAME: 2");
        });
    }

    @Test
    void detectsASecondCreditForOneIncomingPayment() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            jdbc.sql("DROP INDEX journal_entry_one_per_incoming_payment").update();
            UUID payment = credited(jdbc, "CREDITED", cycle(jdbc, "XTS", "OPEN"), 100);
            jdbc.sql("INSERT INTO journal_entry (entry_type, currency, reference) VALUES ('INCOMING_CREDITED', 'XTS', ?)")
                    .param("incoming:" + payment).update();
        });
        assertThat(details(violations, "I1")).hasSize(1);
    }

    @Test
    void detectsACreditOfAnotherAmountOrAccount() throws Exception {
        List<Violation> amount = withPlantedState(jdbc -> {
            UUID payment = incoming(jdbc, "CREDITED", cycle(jdbc, "XTS", "OPEN"), 100, account(jdbc, "XTS"), null, "E-1");
            enter(jdbc, payment, named(jdbc, "DUE-FROM-SIMA-XTS"), 99);
            history(jdbc, payment, "CREDITED");
        });
        assertThat(details(amount, "I2")).hasSize(1);
        assertThat(details(amount, "S2")).containsExactly("DUE-FROM-SIMA-XTS: ledger 99, incoming payments 100");
        List<Violation> account = withPlantedState(jdbc -> {
            UUID payment = credited(jdbc, "CREDITED", cycle(jdbc, "XTS", "OPEN"), 100);
            jdbc.sql("UPDATE incoming_payment SET account_id = ? WHERE id = ?").params(account(jdbc, "XTS"), payment).update();
        });
        assertThat(details(account, "I2")).hasSize(1);
        List<Violation> none = withPlantedState(jdbc ->
                history(jdbc, incoming(jdbc, "CREDITED", cycle(jdbc, "XTS", "OPEN"), 100, account(jdbc, "XTS"), 0L, "E-1"), "CREDITED"));
        assertThat(details(none, "I2")).singleElement().asString().endsWith("entry has nothing");
    }

    @Test
    void detectsAnIncomingPaymentWhoseHistoryEndsElsewhere() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            UUID payment = credited(jdbc, "CREDITED", cycle(jdbc, "XTS", "OPEN"), 100);
            history(jdbc, payment, "SETTLED");
        });
        assertThat(details(violations, "I3")).singleElement().asString().endsWith("is CREDITED, history says CREDITED,SETTLED");
    }

    /** A-16. The narrow check finds what the full one says about the payment, and nothing about others. */
    @Test
    void theCheckOfOnePaymentFindsWhatIsWrongWithItAndOnlyThat() throws Exception {
        try (Connection connection = PostgresTestcontainer.ownerConnection()) {
            try {
                JdbcClient jdbc = JdbcClient.create(new SingleConnectionDataSource(connection, true));
                jdbc.sql("SET LOCAL session_replication_role = replica").update();
                long payer = account(jdbc, "ZAR");
                long payee = account(jdbc, "ZAR");
                UUID broken = payment(jdbc, "CLEARED", payer, payee, 100);
                paymentEntry(jdbc, broken, "ON_US_TRANSFER", payer, payee, 99);
                posting(jdbc, entry(jdbc, "ZAR"), payer, 5, false); // and a balance that no longer adds up
                UUID other = payment(jdbc, "UNKNOWN", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 100);
                InvariantChecker checker = new InvariantChecker(jdbc);

                List<Violation> narrow = checker.check(broken);
                assertThat(narrow).extracting(Violation::invariantId).contains("P3", "P4", "L4");
                assertThat(checker.check()).containsAll(narrow);
                assertThat(narrow).noneMatch(violation -> violation.detail().contains(other.toString()));
                assertThat(checker.check(other)).isNotEmpty().allMatch(violation -> violation.detail().contains(other.toString()));
            } finally {
                connection.rollback();
            }
        }
    }

    @Test
    void detectsACycleThatTheCentralBankDidNotConfirmOrMovedOtherAmountsFor() throws Exception {
        List<Violation> unconfirmed = withPlantedState(jdbc ->
                jdbc.sql("UPDATE settlement_cycle SET closed_at = now() WHERE id = ?").param(cycle(jdbc, "XTS", "SETTLED")).update());
        assertThat(details(unconfirmed, "S4")).singleElement().asString().endsWith("request is missing, and the central bank knows nothing of it");

        List<Violation> different = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            jdbc.sql("UPDATE settlement_cycle SET closed_at = now() WHERE id = ?").param(cycle).update();
            jdbc.sql("INSERT INTO settlement_instruction (cycle_id, state, asked_at, next_attempt_at, confirmed_at) VALUES (?, 'CONFIRMED', now(), now(), now())").param(cycle).update();
            jdbc.sql("INSERT INTO central_bank_settlement (reference, currency) VALUES (?, 'XTS')").param("settlement:" + cycle).update();
            position(jdbc, cycle, "SIMA", 100);
            jdbc.sql("INSERT INTO central_bank_position (reference, bank_code, net_amount) VALUES (?, 'SIMA', 90)").param("settlement:" + cycle).update();
        });
        assertThat(details(different, "S4")).singleElement().asString().endsWith("bank SIMA: settled 100, moved 90");
    }

    @Test
    void detectsAPaymentThatIsReturnedTwiceOrToSomewhereElse() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            UUID incoming = credited(jdbc, "CREDITED", cycle(jdbc, "XTS", "OPEN"), 100);
            long account = jdbc.sql("SELECT account_id FROM incoming_payment WHERE id = ?").param(incoming).query(Long.class).single();
            for (String state : List.of("REVERSED", "ACCEPTED", "ACCEPTED")) {
                UUID payment = payment(jdbc, state, account, account(jdbc, "ZAR"), 100);
                jdbc.sql("INSERT INTO incoming_payment_return (incoming_payment_id, payment_id, operator, reason) VALUES (?, ?, 'x', 'x')")
                        .params(incoming, payment).update();
            }
        });
        assertThat(details(violations, "I4")).hasSize(4).anyMatch(detail -> detail.endsWith("2 returns that did not fail"));
    }

    @Test
    void detectsAnIncomingPaymentLeftOutOfItsSettledCycle() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> credited(jdbc, "CREDITED", cycle(jdbc, "XTS", "SETTLED"), 100));
        assertThat(details(violations, "S3")).singleElement().asString().contains("is CREDITED", "cycle " + lastCycle + " is SETTLED");
    }

    @Test
    void detectsAnIncomingPaymentThatReconciliationSkipped() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long cycle = cycle(jdbc, "XTS", "SETTLED");
            credited(jdbc, "SETTLED", cycle, 100);
            netted(jdbc, cycle, 100, 1);
            settlementEntry(jdbc, cycle, named(jdbc, "SETTLEMENT-XTS"), 100, named(jdbc, "DUE-FROM-SIMA-XTS"), -100);
            jdbc.sql("""
                    INSERT INTO participant_statement (statement_id, participant_code, cycle_id, entry_count, total_amount, payload)
                    VALUES ('STM-PLANTED', 'SIMA', ?, 0, 0, '{}')
                    """).param(cycle).update();
        });
        assertThat(details(violations, "V3")).singleElement().asString().startsWith("incoming payment ").endsWith("STM-PLANTED");
    }

    @Test
    void detectsAnOverdueCycle() throws Exception {
        try (Connection connection = PostgresTestcontainer.ownerConnection()) {
            JdbcClient jdbc = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            jdbc.sql("""
                    INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at)
                    VALUES ('XTS', now()::date, now() - interval '2 hours', now() - interval '10 minutes')
                    """).update();
            InvariantChecker checker = new InvariantChecker(jdbc);
            assertThat(details(checker.unfinishedFor(java.time.Duration.ofMinutes(9)), "V3")).anyMatch(d -> d.endsWith("is not settled"));
            assertThat(details(checker.unfinishedFor(java.time.Duration.ofMinutes(11)), "V3")).noneMatch(d -> d.endsWith("is not settled"));
            connection.rollback();
        }
    }

    /** The cycle most recently planted, for messages that name it. */
    private static long lastCycle;

    /** A cycle from an hour ago until an hour from now. XTS is a currency reserved for testing. */
    /** A credited payment of SIMA's as it should be: its entry, its account and its history. */
    private static UUID credited(JdbcClient jdbc, String state, long cycle, long amount) {
        UUID payment = incoming(jdbc, state, cycle, amount, account(jdbc, "XTS"), null, "E-" + UUID.randomUUID());
        enter(jdbc, payment, named(jdbc, "DUE-FROM-SIMA-XTS"), amount);
        history(jdbc, payment, "CREDITED");
        if (state.equals("SETTLED")) {
            history(jdbc, payment, "SETTLED");
        }
        return payment;
    }

    private static UUID incoming(JdbcClient jdbc, String state, Long cycle, long amount, Long account, Long entry, String endToEnd) {
        UUID id = UUID.randomUUID();
        // The entry is a placeholder until enter() makes the real one.
        Long placeholder = cycle == null ? null : entry != null ? entry : Long.valueOf(-ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE));
        jdbc.sql("""
                        INSERT INTO incoming_payment (id, participant_code, message_id, end_to_end_id, state, creditor_account, account_id,
                                amount, currency, reason_code, report_id, decided_at, journal_entry_id, settlement_cycle_id, payload)
                        VALUES (:id, 'SIMA', :id::text, :endToEnd, :state, 'CUST-X', :account, :amount, 'XTS',
                                CASE WHEN :state = 'REJECTED' THEN 'AC01' END, :id::text, now(), :entry, :cycle, '{}')
                        """)
                .param("id", id).param("endToEnd", endToEnd).param("state", state).param("account", account, java.sql.Types.BIGINT)
                .param("amount", amount).param("entry", placeholder, java.sql.Types.BIGINT)
                .param("cycle", cycle, java.sql.Types.BIGINT).update();
        return id;
    }

    private static void enter(JdbcClient jdbc, UUID payment, long dueFrom, long amount) {
        long entry = jdbc.sql("INSERT INTO journal_entry (entry_type, currency, reference) VALUES ('INCOMING_CREDITED', 'XTS', ?) RETURNING id")
                .param("incoming:" + payment).query(Long.class).single();
        jdbc.sql("UPDATE incoming_payment SET journal_entry_id = ? WHERE id = ?").params(entry, payment).update();
        posting(jdbc, entry, dueFrom, amount, true);
        posting(jdbc, entry, jdbc.sql("SELECT account_id FROM incoming_payment WHERE id = ?").param(payment).query(Long.class).single(),
                -amount, true);
    }

    private static void history(JdbcClient jdbc, UUID payment, String what) {
        jdbc.sql("INSERT INTO incoming_payment_event (incoming_payment_id, what) VALUES (?, ?)").params(payment, what).update();
    }

    /** The positions of a cycle in which SIMA only sent payments. */
    private static void netted(JdbcClient jdbc, long cycle, long amount, int payments) {
        for (String bank : List.of("SIMA", "SETTLE")) {
            jdbc.sql("""
                            INSERT INTO settlement_position (cycle_id, bank_code, payment_count, incoming_count, incoming_amount, net_amount)
                            VALUES (?, ?, 0, ?, ?, ?)
                            """).params(cycle, bank, payments, amount, bank.equals("SIMA") ? -amount : amount).update();
        }
    }

    private static void settlementEntry(JdbcClient jdbc, long cycle, long debit, long amount, long credit, long negative) {
        long entry = jdbc.sql("INSERT INTO journal_entry (entry_type, currency, reference) VALUES ('SETTLEMENT', 'XTS', ?) RETURNING id")
                .param("settlement:" + cycle).query(Long.class).single();
        posting(jdbc, entry, debit, amount, true);
        posting(jdbc, entry, credit, negative, true);
        jdbc.sql("UPDATE settlement_cycle SET journal_entry_id = ? WHERE id = ?").params(entry, cycle).update();
    }

    private static long named(JdbcClient jdbc, String code) {
        return jdbc.sql("SELECT id FROM account WHERE code = ?").param(code).query(Long.class).optional().orElseGet(() -> {
            long id = account(jdbc, "XTS");
            jdbc.sql("UPDATE account SET code = ? WHERE id = ?").params(code, id).update();
            return id;
        });
    }

    private static long cycle(JdbcClient jdbc, String currency, String status) {
        lastCycle = jdbc.sql("""
                INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at, status, settled_at)
                VALUES (:currency, now()::date, now() - interval '1 hour', now() + interval '1 hour', :status,
                        CASE WHEN :status = 'SETTLED' THEN now() END) RETURNING id
                """).param("currency", currency).param("status", status).query(Long.class).single();
        return lastCycle;
    }

    private static void position(JdbcClient jdbc, long cycle, String bank, long net) {
        jdbc.sql("INSERT INTO settlement_position (cycle_id, bank_code, payment_count, net_amount) VALUES (?, ?, 1, ?)")
                .params(cycle, bank, net).update();
    }

    private static void offUsPayment(JdbcClient jdbc, String state, long cycle, long amount, String clearedAfterNow) {
        jdbc.sql("""
                INSERT INTO payment (id, state, payer_account_id, creditor_agent, creditor_account, amount, currency,
                                     settlement_cycle_id, cleared_at)
                VALUES (?, ?, ?, 'SIMA', 'B-1', ?, 'XTS', ?, now() + ?::interval)
                """).params(UUID.randomUUID(), state, account(jdbc, "XTS"), amount, cycle, clearedAfterNow).update();
    }

    /** What the checker says about the accounts of the one entry of a payment from payer, to payee or to SIMA. */
    private static List<String> entryBetween(String state, String type, String debit, String credit) throws Exception {
        return withPlantedState(jdbc -> {
            UUID payment = UUID.randomUUID();
            Map<String, Long> accounts = new HashMap<>();
            for (String name : List.of("payer", "payee", "other", "IN-TRANSIT-ZAR", "DUE-TO-SIMA-ZAR")) {
                accounts.put(name, name.contains("-")
                        ? jdbc.sql("SELECT id FROM account WHERE code = ?").param(name).query(Long.class).single()
                        : named(jdbc, "P-" + name + payment, "ZAR"));
            }
            boolean onUs = type.equals("ON_US_TRANSFER");
            jdbc.sql("""
                    INSERT INTO payment (id, state, payer_account_id, payee_account_id, creditor_agent, creditor_account,
                                         amount, currency, next_check_at, settlement_cycle_id, cleared_at, journal_entry_id)
                    VALUES (:id, :state, :payer, :payee, :bank, :bankAccount, 100, 'ZAR',
                            CASE WHEN :state = 'ACCEPTED' THEN now() END, :cycle, CASE WHEN :state = 'CLEARED' THEN now() END,
                            CASE WHEN :state = 'COMPLETED' THEN -1 END)
                    """)
                    .param("id", payment).param("state", state).param("payer", accounts.get("payer"))
                    .param("payee", onUs ? accounts.get("payee") : null, java.sql.Types.BIGINT)
                    .param("bank", onUs ? null : "SIMA", java.sql.Types.VARCHAR)
                    .param("bankAccount", onUs ? null : "B-1", java.sql.Types.VARCHAR)
                    .param("cycle", state.equals("CLEARED") ? cycle(jdbc, "XTS", "OPEN") : null, java.sql.Types.BIGINT).update();
            paymentEntry(jdbc, payment, type, accounts.get(debit), accounts.get(credit), 100);
        }).stream().filter(v -> v.description().equals("payment entry debits or credits the wrong account"))
                .map(Violation::detail).toList();
    }

    private static long named(JdbcClient jdbc, String code, String currency) {
        long id = account(jdbc, currency);
        jdbc.sql("UPDATE account SET code = ? WHERE id = ?").params(code, id).update();
        return id;
    }

    private static List<String> clearedByOperator(String action) throws Exception {
        return details(withPlantedState(jdbc -> {
            UUID payment = payment(jdbc, "CLEARED", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 100);
            jdbc.sql("INSERT INTO operator_action (action, payment_id, operator, reason) VALUES (?, ?, 'x', 'y')")
                    .params(action, payment).update();
        }), "P5");
    }

    /** P5 violations for a REVERSED payment whose only evidence is one enquiry, asked relative to expiry. */
    private static List<String> reversedAfter(String enquiryOutcome, String askedAfterExpiry, boolean acknowledged)
            throws Exception {
        return details(withPlantedState(jdbc -> {
            UUID payment = payment(jdbc, "REVERSED", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 100);
            UUID message = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO payment_instruction (message_id, payment_id, participant_code, payload, expires_at)
                    VALUES (?, ?, 'SIMA', '{}', now())
                    """).params(message, payment).update();
            jdbc.sql("""
                    INSERT INTO payment_attempt (message_id, kind, attempted_at, outcome, duration_ms)
                    VALUES (?, 'ENQUIRY', now() + ?::interval, ?, 1)
                    """).params(message, askedAfterExpiry, enquiryOutcome).update();
            if (acknowledged) {
                jdbc.sql("INSERT INTO payment_attempt (message_id, outcome, duration_ms) VALUES (?, 'DELIVERED', 1)")
                        .param(message).update();
            }
        }), "P5");
    }

    private static List<String> details(List<Violation> violations, String invariant) {
        return violations.stream().filter(v -> v.invariantId().equals(invariant)).map(Violation::detail).toList();
    }

    private static void log(JdbcClient jdbc, UUID payment, String from, String to) {
        jdbc.sql("INSERT INTO payment_transition (payment_id, from_state, to_state, cause) VALUES (?, ?, ?, 'planted')")
                .params(payment, from, to).update();
    }

    private interface Plant {
        void apply(JdbcClient jdbc) throws Exception;
    }

    private static List<Violation> withPlantedState(Plant plant) throws Exception {
        try (Connection connection = PostgresTestcontainer.ownerConnection()) {
            try {
                JdbcClient jdbc = JdbcClient.create(new SingleConnectionDataSource(connection, true));
                jdbc.sql("SET LOCAL session_replication_role = replica").update();
                plant.apply(jdbc);
                return new InvariantChecker(jdbc).check();
            } finally {
                connection.rollback();
            }
        }
    }

    private static long account(JdbcClient jdbc, String currency) {
        long id = jdbc.sql("INSERT INTO account (code, name, type, currency) VALUES (?, 'x', 'ASSET', ?) RETURNING id")
                .params("IC-" + UUID.randomUUID(), currency).query(Long.class).single();
        // Triggers are disabled in these tests, so create the balance row the trigger normally would.
        jdbc.sql("INSERT INTO account_balance (account_id, normal_sign) VALUES (?, 1)").param(id).update();
        return id;
    }

    private static long entry(JdbcClient jdbc, String currency) {
        return jdbc.sql("INSERT INTO journal_entry (entry_type, currency) VALUES ('TEST', ?) RETURNING id")
                .param(currency).query(Long.class).single();
    }

    private static UUID payment(JdbcClient jdbc, String state, long payer, long payee, long amount) {
        UUID id = UUID.randomUUID();
        Long cycle = List.of("CLEARED", "SETTLED").contains(state) ? cycle(jdbc, "ZAR", "OPEN") : null;
        jdbc.sql("""
                        INSERT INTO payment (id, state, payer_account_id, payee_account_id, amount, currency, next_check_at,
                                             settlement_cycle_id, cleared_at)
                        VALUES (:id, :state, :payer, :payee, :amount, 'ZAR',
                                CASE WHEN :state IN ('ACCEPTED', 'ROUTED', 'UNKNOWN') THEN now() END,
                                :cycle, CASE WHEN :state IN ('CLEARED', 'SETTLED') THEN now() END)
                        """)
                .param("id", id).param("state", state).param("payer", payer).param("payee", payee)
                .param("amount", amount).param("cycle", cycle, java.sql.Types.BIGINT).update();
        return id;
    }

    /** A balanced entry for the payment: debit {@code debit}, credit {@code credit}. */
    private static void paymentEntry(JdbcClient jdbc, UUID payment, String type, long debit, long credit, long amount) {
        long entry = jdbc.sql("INSERT INTO journal_entry (entry_type, currency, reference) VALUES (?, 'ZAR', ?) RETURNING id")
                .params(type, "payment:" + payment).query(Long.class).single();
        posting(jdbc, entry, debit, amount, true);
        posting(jdbc, entry, credit, -amount, true);
    }

    private static void posting(JdbcClient jdbc, long entry, long account, long amount, boolean updateBalance) {
        jdbc.sql("INSERT INTO posting (journal_entry_id, account_id, amount) VALUES (?, ?, ?)")
                .params(entry, account, amount).update();
        if (updateBalance) {
            jdbc.sql("UPDATE account_balance SET balance = balance + ? WHERE account_id = ?")
                    .params(amount, account).update();
        }
    }
}
