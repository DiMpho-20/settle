package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

@IntegrationTest
class SettleApplicationTests {

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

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
    void flywayAppliedBaselineMigration() {
        Boolean applied = jdbc.sql("""
                        SELECT success FROM settle.flyway_schema_history WHERE version = '1'
                        """)
                .query(Boolean.class)
                .single();

        assertThat(applied).isTrue();
    }
}
