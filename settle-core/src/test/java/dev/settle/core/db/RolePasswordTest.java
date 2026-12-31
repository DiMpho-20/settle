package dev.settle.core.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** F-22. A changed password for the application's role used to lock the application out. */
class RolePasswordTest {

    IsolatedDatabase database = IsolatedDatabase.create(1);

    @AfterEach
    void backToTheOldPassword() {
        startWith("settle_app");
        database.close();
    }

    @Test
    void theNextStartSetsAChangedPassword() {
        startWith("it's new");

        assertThat(login("it's new")).isEqualTo("settle_app");
        assertThatThrownBy(() -> login("settle_app")).hasStackTraceContaining("password authentication failed");
    }

    @Test
    void instancesThatStartTogetherDoNotDisturbEachOther() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Object>> starts = IntStream.range(0, 8)
                    .mapToObj(i -> Executors.callable(() -> startWith("shared"))).toList();
            for (var start : pool.invokeAll(starts)) {
                start.get();
            }
        }
        assertThat(login("shared")).isEqualTo("settle_app");
    }

    private void startWith(String password) {
        Flyway.configure().dataSource(PostgresTestcontainer.jdbcUrl(database.name()), "settle", "settle")
                .schemas("settle").defaultSchema("settle").placeholders(Map.of("settle_app_password", password.replace("'", "''")))
                .load().migrate();
    }

    private String login(String password) {
        return JdbcClient.create(new DriverManagerDataSource(PostgresTestcontainer.jdbcUrl(database.name()), "settle_app", password))
                .sql("SELECT current_user").query(String.class).single();
    }
}
