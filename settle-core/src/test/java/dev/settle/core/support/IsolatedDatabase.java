package dev.settle.core.support;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A freshly migrated database of its own inside the shared PostgreSQL container, with a
 * connection pool as the application role.
 *
 * <p>Used by experiments that deliberately corrupt data (for example the naive transfer
 * implementation). The ledger is append only, so damage cannot be cleaned up afterwards; giving
 * each experiment its own database keeps the shared test database, and its invariant checks, clean.
 */
public final class IsolatedDatabase implements AutoCloseable {

    private static final AtomicInteger COUNTER = new AtomicInteger();

    private final String name;
    private final HikariDataSource dataSource;

    private IsolatedDatabase(String name, HikariDataSource dataSource) {
        this.name = name;
        this.dataSource = dataSource;
    }

    public static IsolatedDatabase create(int poolSize) {
        String name = "experiment_" + ProcessHandle.current().pid() + "_" + COUNTER.incrementAndGet();
        PostgresTestcontainer.ownerJdbcClient().sql("CREATE DATABASE " + name).update();

        String url = PostgresTestcontainer.jdbcUrl(name);
        Flyway.configure()
                .dataSource(url, PostgresTestcontainer.POSTGRES.getUsername(), PostgresTestcontainer.POSTGRES.getPassword())
                .schemas("settle")
                .defaultSchema("settle")
                .placeholders(Map.of("settle_app_password", "settle_app"))
                .load()
                .migrate();
        PostgresTestcontainer.ownerJdbcClient()
                .sql("GRANT CONNECT ON DATABASE " + name + " TO settle_app")
                .update();

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername("settle_app");
        config.setPassword("settle_app");
        config.setMaximumPoolSize(poolSize);
        config.setPoolName(name);
        return new IsolatedDatabase(name, new HikariDataSource(config));
    }

    public HikariDataSource dataSource() {
        return dataSource;
    }

    public JdbcClient jdbc() {
        return JdbcClient.create(dataSource);
    }

    public String name() {
        return name;
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
