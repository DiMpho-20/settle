package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.PostgresTestcontainer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

@IntegrationTest
class SettleApplicationTests {

    @LocalServerPort
    int port;

    @Test
    void healthEndpointReportsUp() {
        String body = RestClient.create("http://localhost:" + port)
                .get()
                .uri("/actuator/health")
                .retrieve()
                .body(String.class);

        assertThat(body).contains("\"status\":\"UP\"");
    }

    @Test
    void flywayAppliedAllMigrations() {
        // Flyway history belongs to the owner role; the application role cannot read it.
        JdbcClient owner = PostgresTestcontainer.ownerJdbcClient();
        Boolean applied = owner.sql("""
                        SELECT bool_and(success) AND count(*) >= 1 FROM settle.flyway_schema_history
                        """)
                .query(Boolean.class)
                .single();

        assertThat(applied).isTrue();
    }
}
