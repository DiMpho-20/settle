package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.IntegrationTest;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

@IntegrationTest
class StatusReportApiTest {

    @LocalServerPort
    int port;

    @Autowired
    ParticipantRegistry participants;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        participants.upsert("APITEST", "API test bank", "http://localhost:1");
    }

    @Test
    void unmatchedReportIsAcceptedAndRecorded() {
        ResponseEntity<String> response = post("APITEST", Map.of(
                "messageId", "RPT-" + UUID.randomUUID(),
                "creationDateTime", "2026-12-19T10:00:00Z",
                "originalMessageId", UUID.randomUUID().toString(),
                "originalEndToEndId", UUID.randomUUID().toString(),
                "transactionStatus", "ACSC"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).contains("\"result\":\"UNMATCHED\"");
    }

    @Test
    void unknownParticipantIs404() {
        assertThat(post("NOSUCHBANK", Map.of("messageId", "x")).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void rejectionWithoutAReasonIs400() {
        ResponseEntity<String> response = post("APITEST", Map.of(
                "messageId", "RPT-" + UUID.randomUUID(),
                "originalMessageId", UUID.randomUUID().toString(),
                "originalEndToEndId", UUID.randomUUID().toString(),
                "transactionStatus", "RJCT"));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).contains("invalid-request");
    }

    private ResponseEntity<String> post(String code, Map<String, Object> body) {
        return http.post().uri("/participants/{code}/status-reports", code)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(String.class);
    }
}
