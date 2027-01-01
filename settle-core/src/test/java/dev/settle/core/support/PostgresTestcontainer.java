package dev.settle.core.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real PostgreSQL for integration tests. Locking, isolation and constraint behaviour are what
 * Settle tests, so an in-memory database is never substituted.
 *
 * <p>One container is shared by every test class in the JVM. Flyway migrates as the owner role;
 * the application connects with the same URL and the credentials configured for it.
 */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestcontainer {

    public static final DockerImageName IMAGE = DockerImageName.parse("postgres:18-alpine");

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(IMAGE)
            .withDatabaseName("settle")
            .withUsername("settle")
            .withPassword("settle")
            .withCommand("postgres", "-c", "max_connections=300");

    static {
        POSTGRES.start();
    }

    public static String jdbcUrl() {
        return jdbcUrl("settle");
    }

    public static String jdbcUrl(String database) {
        return "jdbc:postgresql://%s:%d/%s?currentSchema=settle"
                .formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT), database);
    }

    /** For tests that run PostgreSQL's own programs, such as pg_dump. */
    public static String containerId() {
        return POSTGRES.getContainerId();
    }

    /** A client connected as the schema owner, for tests that must act outside the application role. */
    public static JdbcClient ownerJdbcClient() {
        return JdbcClient.create(new DriverManagerDataSource(jdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    /** A single owner connection with auto-commit off. The caller must roll back and close it. */
    public static java.sql.Connection ownerConnection() throws java.sql.SQLException {
        java.sql.Connection connection =
                java.sql.DriverManager.getConnection(jdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    /** A test with this property gets a database without anything that other tests have left behind. */
    public static final String OWN_DATABASE = "settle.test.own-database=true";

    @Bean
    DynamicPropertyRegistrar postgresProperties(Environment environment) {
        String url = environment.getProperty("settle.test.own-database", Boolean.class, false) ? jdbcUrl(newDatabase()) : jdbcUrl();
        return registry -> registry.add("spring.datasource.url", () -> url);
    }

    private static String newDatabase() {
        try (IsolatedDatabase database = IsolatedDatabase.create(1)) {
            return database.name();
        }
    }
}
