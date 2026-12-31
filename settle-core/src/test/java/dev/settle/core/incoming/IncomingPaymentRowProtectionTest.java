package dev.settle.core.incoming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.IncomingMessages;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.PostgresTestcontainer;
import java.util.Currency;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** What PostgreSQL refuses to do to an incoming payment, even for the owner of the tables. */
@IntegrationTest
@Import(IncomingMessages.class)
class IncomingPaymentRowProtectionTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @Autowired IncomingMessages incoming;
    @Autowired ParticipantRegistry participants;
    @Autowired LedgerFixtures fixtures;
    @Autowired JdbcClient appJdbc;

    final JdbcClient owner = PostgresTestcontainer.ownerJdbcClient();
    String bank;
    IncomingPayment credited;
    IncomingPayment rejected;

    @BeforeEach
    void setUp() {
        bank = "ROW" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        participants.upsert(bank, "Bank", "http://localhost:1");
        credited = incoming.receive(IncomingMessages.instruction(bank, fixtures.customer(ZAR, 0).code(), "1.00", ZAR));
        rejected = incoming.receive(IncomingMessages.instruction(bank, "CUST-NOBODY", "1.00", ZAR));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "amount = amount + 1", "state = 'REJECTED'", "message_id = 'other'", "end_to_end_id = 'other'", "account_id = NULL",
        "state = 'SETTLED', amount = amount + 1", "payload = 'other'", "decided_at = decided_at - interval '1 day'",
        "journal_entry_id = NULL", "report_id = 'other'", "debtor_name = 'other'"})
    void aDecisionNeverChanges(String change) {
        for (JdbcClient role : new JdbcClient[] {appJdbc, owner}) {
            assertRefused(role, "UPDATE incoming_payment SET " + change + " WHERE id = '" + credited.id() + "'", "is decided");
        }
    }

    @Test
    void aRejectionIsFinalAndNothingIsDeleted() {
        for (String state : new String[] {"CREDITED", "SETTLED"}) {
            assertRefused(owner, "UPDATE incoming_payment SET state = '" + state + "' WHERE id = '" + rejected.id() + "'", "is decided");
        }
        assertRefused(owner, "DELETE FROM incoming_payment WHERE id = '" + rejected.id() + "'", "is decided");
        assertRefused(owner, "TRUNCATE incoming_payment CASCADE", "append only");
        assertRefused(owner, "DELETE FROM incoming_payment_event WHERE incoming_payment_id = '" + credited.id() + "'", "append only");
        assertRefused(owner, "UPDATE incoming_payment_event SET what = 'SETTLED' WHERE incoming_payment_id = '" + credited.id() + "'",
                "append only");
        assertRefused(appJdbc, "DELETE FROM incoming_payment WHERE id = '" + rejected.id() + "'", "permission denied");
    }

    /** The code can get everything else wrong, and the customer is still credited once. */
    @Test
    void theDatabaseTakesAMessageAReferenceAndACreditOnce() {
        assertRefused(owner, copy("'other-reference'", "message_id"), "incoming_payment_message_once");
        assertRefused(owner, copy("end_to_end_id", "'other-message'"), "incoming_payment_reference_once");
        assertRefused(owner, "INSERT INTO journal_entry (entry_type, currency, reference) VALUES ('X', 'ZAR', 'incoming:"
                + credited.id() + "')", "journal_entry_one_per_incoming_payment");
    }

    @Test
    void aCreditBelongsInAnOpenCycleOfItsTime() {
        assertRefused(owner, """
                INSERT INTO incoming_payment (id, participant_code, message_id, end_to_end_id, state, creditor_account, account_id,
                                              amount, currency, report_id, decided_at, journal_entry_id, settlement_cycle_id, payload)
                SELECT gen_random_uuid(), participant_code, 'm2', 'e2', state, creditor_account, account_id, amount, currency, 'r2-' || id,
                       decided_at - interval '3 days', journal_entry_id, settlement_cycle_id, '{}'
                  FROM incoming_payment WHERE id = '%s'
                """.formatted(credited.id()), "does not belong in settlement cycle");
        assertThat(credited.settlementCycleId()).isNotNull();
    }

    private String copy(String endToEnd, String message) {
        return """
                INSERT INTO incoming_payment (id, participant_code, message_id, end_to_end_id, state, creditor_account, account_id,
                                              amount, currency, report_id, decided_at, settlement_cycle_id, journal_entry_id, payload)
                SELECT gen_random_uuid(), participant_code, %s, %s, state, creditor_account, account_id, amount, currency, 'copy-' || id,
                       decided_at, settlement_cycle_id, (SELECT max(id) FROM journal_entry j WHERE NOT EXISTS (SELECT 1 FROM incoming_payment i WHERE i.journal_entry_id = j.id)), '{}'
                  FROM incoming_payment WHERE id = '%s'
                """.formatted(message, endToEnd, credited.id());
    }

    private static void assertRefused(JdbcClient jdbc, String sql, String why) {
        assertThatThrownBy(() -> jdbc.sql(sql).update()).isInstanceOf(DataAccessException.class).hasMessageContaining(why);
    }
}
