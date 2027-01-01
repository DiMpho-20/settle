package dev.settle.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.InstructionNotReceived;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** How the bank gets its customers' payments to Settle, played by a stub that misbehaves on request. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"sim.payment-lifetime=700ms", "sim.clock-skew-margin=100ms", "sim.request-timeout=300ms", "sim.settle-token=the-secret"})
class PaymentSenderTest {

    @FunctionalInterface
    interface Answer {
        void to(HttpExchange exchange, String messageId) throws IOException;
    }

    @LocalServerPort int port;
    @Autowired JsonMapper json;

    RestClient http;
    HttpServer settle;
    final List<String> requests = new CopyOnWriteArrayList<>();
    final Map<String, PaymentStatusReport> credited = new ConcurrentHashMap<>();
    volatile Answer onInstruction = (exchange, id) -> reply(exchange, 200, credited.get(id));
    volatile Answer onEnquiry = (exchange, id) -> reply(exchange, credited.containsKey(id) ? 200 : 404,
            credited.containsKey(id) ? credited.get(id) : new InstructionNotReceived(id));

    @BeforeEach
    void setUp() throws IOException {
        settle = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        settle.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        settle.createContext("/participants/SIMA/instructions", exchange -> {
            boolean post = exchange.getRequestMethod().equals("POST");
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String id = post ? json.readValue(body, CreditTransferInstruction.class).messageId()
                    : exchange.getRequestURI().getPath().replaceAll(".*/", "");
            requests.add(exchange.getRequestMethod() + " " + id + " " + exchange.getRequestHeaders().getFirst("Settle-Participant-Token"));
            (post ? onInstruction : onEnquiry).to(exchange, id);
        });
        settle.start();
        http = RestClient.builder().baseUrl("http://localhost:" + port).defaultHeader("Settle-Participant-Token", "the-secret")
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        http.put().uri("/admin/settings").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("settleUrl", "http://localhost:" + settle.getAddress().getPort())).retrieve().toBodilessEntity();
    }

    @AfterEach
    void tearDown() {
        http.delete().uri("/admin/behaviour").retrieve().toBodilessEntity();
        settle.stop(0);
    }

    @Test
    void aCreditedPaymentIsSentOnceAndCostsTheCustomerItsAmount() throws Exception {
        long before = balance();
        String id = pay(Map.of("amount", "12.5"), TransactionStatus.ACSC);

        assertThat(await(id)).containsEntry("state", "CREDITED").containsEntry("amount", "12.50");
        assertThat(requests).containsExactly("POST " + id + " the-secret");
        assertThat(balance()).isEqualTo(before - 1_250);
    }

    @Test
    void aRejectedPaymentCostsNothing() throws Exception {
        long before = balance();
        String id = pay(Map.of(), TransactionStatus.RJCT);

        assertThat(await(id)).containsEntry("state", "REJECTED").containsEntry("reason", "AC01");
        assertThat(balance()).isEqualTo(before);
    }

    @Test
    void theSameMessageIsSentAgainUntilThereIsAnAnswer() throws Exception {
        long before = balance();
        Answer good = onInstruction;
        onInstruction = (exchange, id) -> {
            if (requests.size() < 3) {
                reply(exchange, 503, Map.of());
            } else {
                good.to(exchange, id);
            }
        };
        String id = pay(Map.of("answersLost", 1), TransactionStatus.ACSC);

        assertThat(await(id)).containsEntry("state", "CREDITED");
        assertThat(requests).hasSizeBetween(4, 6).allMatch(request -> request.contains(id));
        assertThat(balance()).isEqualTo(before - 100);
    }

    /** Settle credited it, but every answer was lost. Only the enquiry tells, and the customer pays once. */
    @Test
    void afterTheExpiryTheBankAsksAndLearnsOfTheCredit() throws Exception {
        long before = balance();
        onInstruction = (exchange, id) -> { }; // never answers
        String id = pay(Map.of(), TransactionStatus.ACSC);

        assertThat(await(id)).containsEntry("state", "CREDITED");
        assertThat(requests.getLast()).startsWith("GET ");
        assertThat(balance()).isEqualTo(before - 100);
    }

    @Test
    void neverReceivedAfterTheExpiryLeavesTheMoneyWithTheCustomer() throws Exception {
        long before = balance();
        onInstruction = (exchange, id) -> reply(exchange, 503, Map.of());
        Answer good = onEnquiry;
        onEnquiry = (exchange, id) -> {
            if (requests.stream().filter(r -> r.startsWith("GET")).count() < 2) {
                reply(exchange, 404, Map.of("title", "no such page")); // not an answer about this payment
            } else {
                good.to(exchange, id);
            }
        };
        String id = pay(Map.of(), null);

        assertThat(await(id)).containsEntry("state", "NOT_RECEIVED");
        assertThat(requests).filteredOn(r -> r.startsWith("GET")).hasSize(2);
        assertThat(balance()).isEqualTo(before);
    }

    @Test
    void copiesAreSentTogetherAndBookedOnce() throws Exception {
        long before = balance();
        String id = pay(Map.of("copies", 5), TransactionStatus.ACSC);

        assertThat(await(id)).containsEntry("state", "CREDITED");
        assertThat(balance()).isEqualTo(before - 100);
    }

    @Test
    void askingTwiceWithOneIdMakesOnePayment() throws Exception {
        long before = balance();
        String id = pay(Map.of(), TransactionStatus.ACSC);
        await(id);
        assertThat(post(Map.of("messageId", id, "creditorAccount", "CUST-1", "amount", "1.00")).getBody()).containsEntry("state", "CREDITED");
        assertThat(balance()).isEqualTo(before - 100);
    }

    @Test
    void aBankThatIsOutOfOrderTakesNoPayments() {
        http.put().uri("/admin/behaviour").contentType(MediaType.APPLICATION_JSON).body(Map.of("instructionFault", "UNAVAILABLE"))
                .retrieve().toBodilessEntity();
        assertThat(post(Map.of("creditorAccount", "CUST-1", "amount", "1.00")).getStatusCode().value()).isEqualTo(503);
    }

    @Test
    void whatCannotBeAPaymentIsRefused() {
        assertThat(post(Map.of("amount", "1.00")).getStatusCode().value()).isEqualTo(400);
        assertThat(post(Map.of("creditorAccount", "CUST-1", "amount", "1.001")).getStatusCode().value()).isEqualTo(400);
        assertThat(post(Map.of("creditorAccount", "CUST-1", "amount", "1", "debtorAccount", "B-9")).getStatusCode().value()).isEqualTo(400);
        assertThat(http.get().uri("/payments/unknown").retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(404);
    }

    /** @param answer what Settle decides about it; null if it never gets it */
    private String pay(Map<String, Object> how, TransactionStatus answer) {
        String id = "MSG-" + UUID.randomUUID();
        if (answer != null) {
            credited.put(id, new PaymentStatusReport("RPT-1", null, id, "E", answer, answer == TransactionStatus.RJCT ? "AC01" : null, null));
        }
        Map<String, Object> body = new HashMap<>(Map.of("messageId", id, "creditorAccount", "CUST-1", "amount", "1.00"));
        body.putAll(how);
        assertThat(post(body).getStatusCode().value()).isEqualTo(202);
        return id;
    }

    private ResponseEntity<Map> post(Map<String, Object> body) {
        return http.post().uri("/payments").contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> await(String id) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Map<String, Object> payment = http.get().uri("/payments/{id}", id).retrieve().body(Map.class);
            if (!payment.get("state").equals("SENT")) {
                return payment;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no outcome for " + id);
    }

    private long balance() {
        return ((Number) http.get().uri("/accounts/B-100").retrieve().body(Map.class).get("balanceMinorUnits")).longValue();
    }

    private void reply(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
