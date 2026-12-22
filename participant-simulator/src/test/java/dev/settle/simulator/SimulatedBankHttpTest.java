package dev.settle.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.settle.messages.CreditTransferInstruction;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SimulatedBankHttpTest {

    @LocalServerPort
    int port;

    RestClient http;
    HttpServer settleStub;
    final List<String> reports = new CopyOnWriteArrayList<>();
    final List<String> sent = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        settleStub = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        settleStub.createContext("/participants/SIMA/status-reports", exchange -> {
            String report = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            // A report from the previous test can still be on its way when this one starts.
            if (sent.stream().anyMatch(report::contains)) {
                reports.add(report);
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        settleStub.start();
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        http.put().uri("/admin/settings").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("settleUrl", "http://localhost:" + settleStub.getAddress().getPort(), "reportDelayMillis", 10))
                .retrieve().toBodilessEntity();
    }

    @AfterEach
    void tearDown() {
        behave(Map.of());
        settleStub.stop(0);
    }

    @Test
    void creditsAKnownAccountAndReportsAcceptance() throws Exception {
        var instruction = instruction("B-200", "12.34");

        int status = http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON).body(instruction)
                .retrieve().toBodilessEntity().getStatusCode().value();

        assertThat(status).isEqualTo(202);
        awaitReports(1);
        assertThat(reports.getFirst()).contains("\"transactionStatus\":\"ACSC\"", instruction.endToEndId());
        assertThat(balance("B-200")).isEqualTo(1234);
    }

    @Test
    void duplicateInstructionHasOneEffectAndOneReport() throws Exception {
        var instruction = instruction("B-300", "1.00");
        for (int i = 0; i < 3; i++) {
            http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON).body(instruction)
                    .retrieve().toBodilessEntity();
        }
        awaitReports(1);
        TimeUnit.MILLISECONDS.sleep(200);
        assertThat(reports).hasSize(1);
        assertThat(balance("B-300")).isEqualTo(100);
    }

    @Test
    void unknownAccountIsRejectedWithAC01() throws Exception {
        http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON).body(instruction("NOPE", "1.00"))
                .retrieve().toBodilessEntity();
        awaitReports(1);
        assertThat(reports.getFirst()).contains("\"transactionStatus\":\"RJCT\"", "\"statusReason\":\"AC01\"");
    }

    @Test
    void statusEnquiryReturnsTheOutcome() throws Exception {
        var instruction = instruction("B-100", "2.00");
        http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON).body(instruction).retrieve().toBodilessEntity();
        String status = http.get().uri("/instructions/{id}", instruction.messageId()).retrieve().body(String.class);
        assertThat(status).contains("ACSC");
        assertThat(http.get().uri("/instructions/{id}", "unknown").retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void anInstructionNeverReceivedIsNamedInThe404() {
        var response = http.get().uri("/instructions/{id}", "MSG-lost").retrieve().toEntity(String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getBody()).isEqualTo("{\"originalMessageId\":\"MSG-lost\"}");
    }

    @Test
    void lostInstructionLeavesNoTraceAtTheBank() {
        behave(Map.of("instructionFault", "LOSE", "holdMillis", 1));
        var instruction = instruction("B-100", "1.00");
        long before = balance("B-100");

        assertThat(send(instruction)).isEqualTo(504);

        assertThat(enquire(instruction.messageId())).contains("originalMessageId").doesNotContain("transactionStatus");
        assertThat(balance("B-100")).isEqualTo(before);
    }

    @Test
    void slowProcessingReportsPendingFirstThenTheOutcome() throws Exception {
        behave(Map.of("processingMillis", 300));
        var instruction = instruction("B-100", "1.00");

        assertThat(send(instruction)).isEqualTo(202);

        assertThat(enquire(instruction.messageId())).contains("\"PDNG\"");
        awaitReports(2);
        assertThat(reports.get(0)).contains("\"PDNG\"");
        assertThat(reports.get(1)).contains("\"ACSC\"");
        assertThat(enquire(instruction.messageId())).contains("\"ACSC\"");
    }

    @Test
    void repeatedReportsShareOneMessageIdAndContradictionsDoNot() throws Exception {
        behave(Map.of("reportCopies", 2, "contradictReport", true));

        send(instruction("B-100", "1.00"));

        awaitReports(3);
        assertThat(reports.get(0)).isEqualTo(reports.get(1)).contains("\"ACSC\"");
        assertThat(reports.get(2)).contains("\"RJCT\"");
    }

    @Test
    void forcedRejectionCreditsNobody() throws Exception {
        behave(Map.of("rejectReason", "NARR"));
        long before = balance("B-100");

        send(instruction("B-100", "1.00"));

        awaitReports(1);
        assertThat(reports.getFirst()).contains("\"RJCT\"", "\"NARR\"");
        assertThat(balance("B-100")).isEqualTo(before);
    }

    private int send(CreditTransferInstruction instruction) {
        return http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON).body(instruction)
                .retrieve().toBodilessEntity().getStatusCode().value();
    }

    private String enquire(String messageId) {
        return http.get().uri("/instructions/{id}", messageId).retrieve().body(String.class);
    }

    private void behave(Map<String, Object> behaviour) {
        http.put().uri("/admin/behaviour").contentType(MediaType.APPLICATION_JSON).body(behaviour)
                .retrieve().toBodilessEntity();
    }

    private long balance(String account) {
        Map<?, ?> body = http.get().uri("/accounts/{a}", account).retrieve().body(Map.class);
        return ((Number) body.get("balanceMinorUnits")).longValue();
    }

    private void awaitReports(int n) throws InterruptedException {
        for (int i = 0; i < 100 && reports.size() < n; i++) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertThat(reports).hasSizeGreaterThanOrEqualTo(n);
    }

    private CreditTransferInstruction instruction(String account, String amount) {
        String messageId = "MSG-" + UUID.randomUUID();
        sent.add(messageId);
        return new CreditTransferInstruction(messageId, Instant.now(), UUID.randomUUID().toString(),
                amount, "ZAR", "Alice", "CUST-1", "SETTLE", "Bob", account, "SIMA", null,
                Instant.now().plusSeconds(20));
    }
}
