package dev.settle.core.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.TransactionSystemException;

/** Only what may succeed a moment later may be answered with 503. */
class TemporaryDatabaseFailureTest {

    @ParameterizedTest
    @ValueSource(strings = {"55P03", "57014", "40P01", "40001", "53300", "57P01", "08006"})
    void aLockATimeoutOrALostConnectionIsTemporary(String state) {
        assertThat(TemporaryDatabaseFailure.is(new RuntimeException(new SQLException("x", state)))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"23505", "23514", "22003", "42P01", "42501", "28P01"})
    void aBrokenRuleABadValueOrAMistakeInTheSqlIsNot(String state) {
        assertThat(TemporaryDatabaseFailure.is(new RuntimeException(new SQLException("x", state)))).isFalse();
    }

    /** The pool reports a connection that broke during a commit without an SQL state. */
    @Test
    void losingTheConnectionWhileEndingATransactionIsTemporary() {
        assertThat(TemporaryDatabaseFailure.is(
                new TransactionSystemException("JDBC rollback failed", new SQLException("Connection is closed")))).isTrue();
    }

    @Test
    void waitingInVainForAConnectionIsTemporaryAndOtherErrorsAreNot() {
        assertThat(TemporaryDatabaseFailure.is(new RuntimeException(new SQLTransientConnectionException("x")))).isTrue();
        assertThat(TemporaryDatabaseFailure.is(new SQLException("no state"))).isFalse();
        assertThat(TemporaryDatabaseFailure.is(new IllegalStateException())).isFalse();
    }
}
