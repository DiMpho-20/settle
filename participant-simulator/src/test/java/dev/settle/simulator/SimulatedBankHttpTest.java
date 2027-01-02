package dev.settle.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.settle.messages.BankStatement;
import dev.settle.messages.CreditTransferInstruction;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * All tests share one bank, whose books only ever grow. A test therefore compares a balance with the
 * one it started from, and never expects an account to be empty.
 */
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
        long before = balance("B-200");

        int status = http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON).body(instruction)
                .retrieve().toBodilessEntity().getStatusCode().value();

        assertThat(status).isEqualTo(202);
        awaitReports(1);
        assertThat(reports.getFirst()).contains("\"transactionStatus\":\"ACSC\"", instruction.endToEndId());
        assertThat(balance("B-200")).isEqualTo(before + 1234);
    }

    @Test
    void duplicateInstructionHasOneEffectAndOneReport() throws Exception {
        var instruction = instruction("B-300", "1.00");
        long before = balance("B-300");
        for (int i = 0; i < 3; i++) {
            http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON).body(instruction)
                    .retrieve().toBodilessEntity();
        }
        awaitReports(1);
        TimeUnit.MILLISECONDS.sleep(200);
        assertThat(reports).hasSize(1);
        assertThat(balance("B-300")).isEqualTo(before + 100);
    }

    @Test
    void unknownAccountIsRejectedWithAC01() throws Exception {
        http.post().uri("/instructions").contentType(MediaType.APPLICATION_JSON).body(instruction("NOPE", "1.00"))
                .retrieve().toBodilessEntity();
        awaitReports(1);
        assertThat(reports.getFirst()).contains("\"transactionStatus\":\"RJCT\"", "\"statusReason\":\"AC01\"");
    }

    @Test
    void anAnswerCanStopHalfwayAfterThePaymentWasMade() throws Exception {
        behave(Map.of("instructionFault", "STALL_ANSWER", "holdMillis", 1_000, "reportCopies", 0));
        var instruction = instruction("B-200", "3.00");
        long before = balance("B-200");
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/instructions"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JsonMapper.builder().build().writeValueAsString(instruction)))
                .build();

        try (var client = HttpClient.newHttpClient()) {
            HttpResponse<InputStream> answer = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            long headersAt = System.nanoTime();

            assertThat(answer.statusCode()).as("the status arrives at once").isEqualTo(202);
            assertThat((char) answer.body().read()).as("and so does the start of the body").isEqualTo('{');
            assertThat(balance("B-200")).as("the bank has already paid").isEqualTo(before + 300);
            answer.body().readAllBytes();
            assertThat(Duration.ofNanos(System.nanoTime() - headersAt)).as("the rest is held back")
                    .isGreaterThan(Duration.ofMillis(700));
        }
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

    @Test
    void theStatementListsWhatWasCredited() throws Exception {
        long before = balance("B-100");
        Instant from = Instant.now();
        var first = instruction("B-100", "1.50");
        var second = instruction("B-200", "2.00");
        send(first);
        send(second);
        send(instruction("NO-SUCH-ACCOUNT", "9.00"));
        awaitReports(3);

        BankStatement statement = statement(from);

        assertThat(statement.servicer()).isEqualTo("SIMA");
        assertThat(statement.entries()).extracting(BankStatement.Entry::originalMessageId)
                .containsExactly(first.messageId(), second.messageId());
        assertThat(statement.numberOfEntries()).isEqualTo(2);
        assertThat(statement.sum()).isEqualTo("3.50");
        assertThat(balance("B-100")).isEqualTo(before + 150);
    }

    @Test
    void aStatementCanBeWrongWhileTheBooksStayRight() throws Exception {
        Instant from = Instant.now();
        var instruction = instruction("B-100", "1.50");
        send(instruction);
        awaitReports(1);
        long booked = balance("B-100");

        behave(Map.of("statementFault", "OMIT_LINE"));
        assertThat(statement(from).entries()).isEmpty();
        behave(Map.of("statementFault", "REPEAT_LINE"));
        assertThat(statement(from).sum()).isEqualTo("3.00");
        behave(Map.of("statementFault", "WRONG_AMOUNT"));
        assertThat(statement(from).entries().getFirst().amount()).isEqualTo("1.51");
        behave(Map.of("statementFault", "WRONG_ACCOUNT"));
        assertThat(statement(from).entries().getFirst().creditorAccount()).isEqualTo("NOT-B-100");
        behave(Map.of("statementFault", "INVENT_LINE"));
        assertThat(statement(from).entries()).hasSize(2);
        behave(Map.of("statementFault", "UNAVAILABLE"));
        assertThat(statementStatus(from, Instant.now())).isEqualTo(503);

        behave(Map.of());
        assertThat(statement(from).entries()).singleElement()
                .satisfies(entry -> assertThat(entry.amount()).isEqualTo("1.50"));
        assertThat(balance("B-100")).isEqualTo(booked);
        assertThat(statementStatus(from, Instant.now().plusSeconds(60))).as("the period is not over").isEqualTo(409);
    }

    @Test
    void aFailureForOneReferenceLeavesTheOthersAlone() {
        http.put().uri("/admin/behaviour/references/{r}", "Failure lab 1").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("instructionFault", "LOSE", "holdMillis", 1)).retrieve().toBodilessEntity();
        var broken = instruction("B-100", "1.00", "Failure lab 1");
        var usual = instruction("B-100", "1.00", "Rent");

        assertThat(send(broken)).isEqualTo(504);
        assertThat(send(usual)).isEqualTo(202);

        assertThat(credits(broken)).isZero();
        assertThat(credits(usual)).isEqualTo(1);
    }

    @Test
    void aPaymentDeliveredTwiceIsCreditedOnce() {
        var instruction = instruction("B-100", "1.00");
        send(instruction);
        send(instruction);

        assertThat(credits(instruction)).isEqualTo(1);
    }

    /** A statement with the lines before the restart missing would accuse Settle of payments never made. */
    @Test
    void aBankWithoutAJournalRefusesAStatementForTheTimeBeforeItStarted() {
        Map<?, ?> about = http.get().uri("/about").retrieve().body(Map.class);
        assertThat(about.get("keepsBooks")).isEqualTo(false);
        Instant since = Instant.parse((String) about.get("booksSince"));

        assertThat(statementStatus(since.minusSeconds(1), Instant.now())).isEqualTo(410);
        assertThat(statementStatus(since, Instant.now())).isEqualTo(200);
    }

    /** What a bank does that is out of order for a while, without anybody having to put it back. */
    @Test
    void aBankThatWasToldToFailForAWhileRecoversByItself() throws Exception {
        assertThat(http.get().uri("/about").retrieve().body(Map.class)).as("usually").extracting("profile", "asUsual").containsExactly("RELIABLE", true);
        behave(Map.of("instructionFault", "UNAVAILABLE", "recoverAfterMillis", 400));
        var instruction = instruction("B-100", "1.00");

        assertThat(send(instruction)).isEqualTo(503);
        assertThat(http.get().uri("/about").retrieve().body(Map.class)).extracting("asUsual").isEqualTo(false);
        Instant longest = Instant.now().plusSeconds(5);
        while (send(instruction) != 202) {
            assertThat(Instant.now()).as("it should be back by now").isBefore(longest);
            Thread.sleep(50);
        }
        assertThat(http.get().uri("/about").retrieve().body(Map.class)).extracting("asUsual").isEqualTo(true);
        assertThat(credits(instruction)).isEqualTo(1);
    }

    private int credits(CreditTransferInstruction instruction) {
        Map<?, ?> body = http.get().uri("/credits/{id}", instruction.endToEndId()).retrieve().body(Map.class);
        return ((Number) body.get("credits")).intValue();
    }

    private BankStatement statement(Instant from) {
        return http.get().uri("/statements?currency=ZAR&from={from}&to={to}", from, Instant.now()).retrieve()
                .body(BankStatement.class);
    }

    private int statementStatus(Instant from, Instant to) {
        return http.get().uri("/statements?currency=ZAR&from={from}&to={to}", from, to).retrieve().toBodilessEntity()
                .getStatusCode().value();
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
        return instruction(account, amount, null);
    }

    private CreditTransferInstruction instruction(String account, String amount, String reference) {
        String messageId = "MSG-" + UUID.randomUUID();
        sent.add(messageId);
        return new CreditTransferInstruction(messageId, Instant.now(), UUID.randomUUID().toString(),
                amount, "ZAR", "Alice", "CUST-1", "SETTLE", "Bob", account, "SIMA", reference,
                Instant.now().plusSeconds(20));
    }
}
