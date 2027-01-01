package dev.settle.core.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.settle.core.support.IntegrationTest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** ADR-0014: the limits as PostgreSQL and the driver have them, not as the configuration spells them. */
@IntegrationTest
class ConnectionLimitsTest {

    @Autowired HikariDataSource pool;
    @Autowired Flyway flyway;
    @Autowired TransactionRunner tx;
    @Autowired JdbcClient jdbc;

    @Test
    void everyConnectionOfThePoolHasTheLimits() throws SQLException {
        assertThat(pool.getMaximumPoolSize()).isEqualTo(10);
        assertThat(pool.getConnectionTimeout()).isEqualTo(5_000);
        List<Connection> all = new ArrayList<>();
        try {
            for (int i = 0; i < 5; i++) { // half of them; the application may need some meanwhile
                Connection connection = pool.getConnection();
                all.add(connection);
                assertThat(limits(connection)).containsExactly("2s", "30s", "30s");
                assertThat(connection.getNetworkTimeout()).as("socketTimeout").isEqualTo(35_000);
            }
        } finally {
            for (Connection connection : all) {
                connection.close();
            }
        }
    }

    /** A host's proxy may drop what is sent when connecting, as Neon's does: the schema and the limits still apply. */
    @Test
    void aConnectionSetsItsSchemaAndLimitsItself() throws SQLException {
        HikariConfig config = new HikariConfig();
        pool.copyStateTo(config);
        config.setPoolName("without-startup-settings");
        config.setJdbcUrl(pool.getJdbcUrl().replaceAll("[?&]currentSchema=[^&]*", ""));
        config.getDataSourceProperties().remove("options");
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(0);
        try (HikariDataSource withoutStartupSettings = new HikariDataSource(config);
                Connection connection = withoutStartupSettings.getConnection()) {
            assertThat(limits(connection)).containsExactly("2s", "30s", "30s");
            JdbcClient one = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            assertThat(one.sql("SHOW search_path").query(String.class).single()).isEqualTo("settle");
            assertThat(one.sql("SELECT count(*) FROM account").query(Long.class).single()).isNotNegative();
        }
    }

    @Test
    void migrationsHaveNone() throws SQLException {
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            assertThat(limits(connection)).containsExactly("0", "0", "0");
        }
    }

    /** The wait for an idempotency key and the one for a customer's row have limits of their own, which end with them. */
    @Test
    void aLimitSetInsideATransactionDoesNotStayWithTheConnection() {
        String during = tx.run(status -> {
            jdbc.sql("SET LOCAL lock_timeout = '500ms'").update();
            return jdbc.sql("SHOW lock_timeout").query(String.class).single();
        });
        assertThat(during).isEqualTo("500ms");
        for (int i = 0; i < 20; i++) {
            assertThat(tx.<String>run(status -> jdbc.sql("SHOW lock_timeout").query(String.class).single())).isEqualTo("2s");
        }
    }

    private static List<String> limits(Connection connection) {
        JdbcClient one = JdbcClient.create(new SingleConnectionDataSource(connection, true));
        return Stream.of("lock_timeout", "statement_timeout", "idle_in_transaction_session_timeout")
                .map(name -> one.sql("SHOW " + name).query(String.class).single()).toList();
    }
}
