package dev.settle.core.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class HostedDatabaseUrlTest {

    @Test
    void turnsAHostingPlatformUrlIntoJdbcSettings() {
        assertThat(HostedDatabaseUrl.parse("postgres://settle:p%40ss%3Aword@dpg-abc-a:5432/settle_xyz"))
                .containsEntry("SETTLE_DB_URL", "jdbc:postgresql://dpg-abc-a:5432/settle_xyz?currentSchema=settle")
                .containsEntry("SETTLE_DB_OWNER", "settle")
                .containsEntry("SETTLE_DB_OWNER_PASSWORD", "p@ss:word");
    }

    @Test
    void defaultsThePort() {
        assertThat(HostedDatabaseUrl.parse("postgresql://u:p@db.internal/settle"))
                .containsEntry("SETTLE_DB_URL", "jdbc:postgresql://db.internal:5432/settle?currentSchema=settle");
    }

    @Test
    void refusesSomethingElse() {
        assertThatThrownBy(() -> HostedDatabaseUrl.parse("mysql://u:p@h/d")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostedDatabaseUrl.parse("postgres://h/d")).isInstanceOf(IllegalArgumentException.class);
    }
}
