package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.ledger.Account;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import java.util.Currency;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class OffUsBootstrapTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @Autowired
    OffUsBootstrap bootstrap;

    @Autowired
    ParticipantRegistry registry;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    LedgerFixtures fixtures;

    @Test
    void startUpSyncIsIdempotent() throws Exception {
        bootstrap.run(null);
        bootstrap.run(null);

        assertThat(registry.find("SIMA")).isPresent();
        assertThat(count("SELECT count(*) FROM participant WHERE code = 'SIMA'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM account WHERE code = 'IN-TRANSIT-ZAR'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM account WHERE code = 'DUE-TO-SIMA-ZAR'")).isEqualTo(1);
    }

    @Test
    void paymentMustHaveExactlyOneKindOfBeneficiary() {
        Account payer = fixtures.customer(ZAR, 0);
        Account payee = fixtures.customer(ZAR, 0);

        assertThatThrownBy(() -> insertPayment(payer.id().value(), payee.id().value(), "SIMA", "B-1"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertPayment(payer.id().value(), null, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertPayment(payer.id().value(), null, "SIMA", null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertPayment(payer.id().value(), null, "NOPE", "B-1"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void insertPayment(long payer, Long payee, String agent, String account) {
        jdbc.sql("""
                        INSERT INTO payment (id, state, payer_account_id, payee_account_id, amount, currency,
                                             creditor_agent, creditor_account)
                        VALUES (?, 'RECEIVED', ?, ?, 100, 'ZAR', ?, ?)
                        """)
                .params(UUID.randomUUID(), payer, payee, agent, account)
                .update();
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }
}
