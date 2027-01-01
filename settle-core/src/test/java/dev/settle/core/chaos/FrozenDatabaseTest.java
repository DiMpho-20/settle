package dev.settle.core.chaos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.settle.core.db.TemporaryDatabaseFailure;
import dev.settle.core.support.PostgresTestcontainer;
import java.net.URI;
import java.sql.Connection;
import java.time.Duration;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * PostgreSQL accepts a statement and then says nothing, as when its machine freezes or a firewall
 * forgets the connection. The limits that PostgreSQL enforces are of no use then.
 */
class FrozenDatabaseTest {

    /** The pool as application.yaml configures it. */
    private final ApplicationContextRunner settle = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class));

    @Test
    void aStatementWithoutAnAnswerEndsAsATemporaryFailure() throws Exception {
        URI database = URI.create(PostgresTestcontainer.jdbcUrl().substring("jdbc:".length()));
        try (FlakyLink link = new FlakyLink(database.getHost(), database.getPort())) {
            settle.withPropertyValues("SETTLE_DB_SOCKET_TIMEOUT=1", "SETTLE_DB_USER=settle", "SETTLE_DB_PASSWORD=settle",
                    "SETTLE_DB_URL=jdbc:postgresql://localhost:" + link.port() + "/settle?currentSchema=settle").run(context -> {
                try (Connection connection = context.getBean(DataSource.class).getConnection()) {
                    link.delay(60_000);
                    Throwable failure = assertTimeoutPreemptively(Duration.ofSeconds(10),
                            () -> catchThrowable(() -> connection.createStatement().execute("SELECT 1")));
                    assertThat(TemporaryDatabaseFailure.is(failure)).as(String.valueOf(failure)).isTrue();
                }
            });
        }
    }

    /** Otherwise it would cut off statements that PostgreSQL still allows. */
    @Test
    void theDriverWaitsLongerThanAStatementMayTake() {
        settle.run(context -> {
            String pool = "spring.datasource.hikari.data-source-properties.";
            String everyConnection = context.getEnvironment().getProperty("spring.datasource.hikari.connection-init-sql");
            assertThat(everyConnection).contains("statement_timeout = '30s'");
            assertThat(context.getEnvironment().getProperty(pool + "socketTimeout", Integer.class)).isGreaterThan(30);
        });
    }
}
