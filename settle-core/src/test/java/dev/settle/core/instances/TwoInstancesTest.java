package dev.settle.core.instances;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.SettleApplication;
import dev.settle.core.api.EndToEndClient;
import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.support.Await;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.JvmProcess;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedBankProcess;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClient;

/**
 * Two Settle processes on one database, each with all of its background jobs. They share nothing
 * else, so whatever keeps the books right here is in PostgreSQL and not in the memory of a process.
 */
class TwoInstancesTest {

    static final Duration PATIENCE = Duration.ofSeconds(40);
    static final String BANK = "SIMA";

    static IsolatedDatabase database;
    static SimulatedBankProcess bank;
    static List<JvmProcess> instances;
    static List<RestClient> clients;

    record Answer(int status, Map<?, ?> body) {

        Object id() {
            return body.get("id");
        }
    }

    @BeforeAll
    static void start() throws Exception {
        database = IsolatedDatabase.create(2);
        Path logs = Files.createDirectories(Path.of("target", "instances"));
        int[] ports = {freePort(), freePort()};
        // The bank knows one address, as a bank would. Settle asks about reports that do not get through.
        bank = new SimulatedBankProcess(BANK, List.of("B-1"), null, "http://localhost:" + ports[0]).start();
        instances = new ArrayList<>();
        for (int port : ports) {
            instances.add(new JvmProcess(SettleApplication.class, port, settings(), logs.resolve("settle-" + instances.size() + ".log")));
        }
        instances.forEach(instance -> instance.start(Map.of())); // together, so that they also migrate together
        instances.forEach(instance -> assertThat(instance.awaitReady(Duration.ofSeconds(90))).as("it starts").isTrue());
        clients = instances.stream().map(instance -> {
            var requests = new SimpleClientHttpRequestFactory();
            requests.setReadTimeout(Duration.ofSeconds(15));
            return RestClient.builder().baseUrl(instance.url()).requestFactory(requests)
                    .defaultStatusHandler(HttpStatusCode::isError, (request, response) -> {}).build();
        }).toList();
    }

    private static Map<String, String> settings() {
        Map<String, String> settings = new HashMap<>();
        settings.put("spring.datasource.url", PostgresTestcontainer.jdbcUrl(database.name()));
        settings.put("settle.switch.participants[0].code", BANK);
        settings.put("settle.switch.participants[0].base-url", bank.url());
        settings.put("settle.outbox.poll-interval", "100ms");
        settings.put("settle.resolution.sweep-interval", "200ms");
        settings.put("settle.resolution.report-deadline", "2s");
        settings.put("settle.resolution.first-enquiry-delay", "300ms");
        settings.put("settle.settlement.cycle-length", "2s");
        settings.put("settle.settlement.poll-interval", "100ms");
        settings.put("settle.reconciliation.poll-interval", "100ms");
        return settings;
    }

    @AfterAll
    static void stop() {
        instances.forEach(JvmProcess::close);
        bank.close();
        database.close();
    }

    @AfterEach
    void theBooksAreRight() {
        assertThat(new InvariantChecker(database.jdbc()).check()).isEmpty();
    }

    @Test
    void oneRequestSentToBothAtOnceMakesOnePayment() throws Exception {
        long payer = new EndToEndClient(clients.getFirst()).openAccount("100.00");
        for (int round = 0; round < 5; round++) {
            String key = UUID.randomUUID().toString();

            List<Answer> answers = atOnce(16, i -> offUs(clients.get(i % 2), key, payer, "1.00"));

            assertThat(answers).extracting(Answer::status).containsOnly(202);
            assertThat(answers).extracting(Answer::id).containsOnly(answers.getFirst().id());
        }
        assertThat(new EndToEndClient(clients.getLast()).balance(payer)).isEqualTo("95.00");
        assertThat(paymentsOf(payer)).isEqualTo(5);
    }

    @Test
    void theSameMoneyCannotBeSpentOnceAtEach() throws Exception {
        long payer = new EndToEndClient(clients.getFirst()).openAccount("100.00");
        long payee = new EndToEndClient(clients.getLast()).openAccount(null);

        List<Answer> answers = atOnce(32, i -> onUs(clients.get(i % 2), payer, payee, "10.00"));

        assertThat(answers).extracting(Answer::status).containsOnly(201);
        assertThat(answers).filteredOn(answer -> "COMPLETED".equals(answer.body().get("state"))).hasSize(10);
        assertThat(answers).filteredOn(answer -> "REJECTED".equals(answer.body().get("state"))).hasSize(22);
        assertThat(new EndToEndClient(clients.getFirst()).balance(payer)).isEqualTo("0.00");
        assertThat(new EndToEndClient(clients.getLast()).balance(payee)).isEqualTo("100.00");
    }

    @Test
    void theirBackgroundJobsShareTheWorkAndDoNotRepeatIt() throws Exception {
        long payer = new EndToEndClient(clients.getFirst()).openAccount("100.00");
        long credited = bank.balance("B-1");

        atOnce(40, i -> offUs(clients.get(i % 2), UUID.randomUUID().toString(), payer, "1.00"));
        Await.until(PATIENCE, () -> count("SELECT count(*) FROM payment WHERE state = 'SETTLED' AND payer_account_id = " + payer) == 40);

        assertThat(bank.balance("B-1") - credited).isEqualTo(4_000);
        assertThat(count("""
                SELECT count(*) FROM payment_attempt a JOIN payment_instruction i ON i.message_id = a.message_id
                  JOIN payment p ON p.id = i.payment_id
                 WHERE a.kind = 'INSTRUCTION' AND p.payer_account_id =\s""" + payer)).as("each was sent by one of them").isEqualTo(40);
        Await.until(PATIENCE, () -> count("""
                SELECT count(*) FROM payment p JOIN reconciliation_item r ON r.payment_id = p.id AND r.result = 'MATCHED'
                 WHERE p.payer_account_id =\s""" + payer) == 40);
    }

    /** A bank that repeats itself can reach the two at the same moment, so only the database can tell that it is one message. */
    @Test
    void copiesOfABanksMessageAtBothCreditTheCustomerOnce() throws Exception {
        long customer = new EndToEndClient(clients.getFirst()).openAccount(null);
        String code = database.jdbc().sql("SELECT code FROM account WHERE id = ?").param(customer).query(String.class).single();
        for (int round = 0; round < 5; round++) {
            String id = UUID.randomUUID().toString();

            List<Answer> answers = atOnce(16, i -> instruct(clients.get(i % 2), "MSG-" + id, "E2E-" + id, code));
            List<Answer> newMessages = atOnce(8, i -> instruct(clients.get(i % 2), "MSG-" + id + "-" + i, "E2E-" + id, code));

            assertThat(answers).extracting(Answer::status).containsOnly(200);
            assertThat(answers).extracting(answer -> (Object) answer.body().get("messageId")).as("one answer, repeated")
                    .containsOnly(answers.getFirst().body().get("messageId"));
            assertThat(answers.getFirst().body().get("transactionStatus")).isEqualTo("ACSC");
            assertThat(newMessages).extracting(answer -> (Object) answer.body().get("statusReason")).containsOnly("AM05");
        }
        assertThat(new EndToEndClient(clients.getLast()).balance(customer)).isEqualTo("5.00");
        Await.until(PATIENCE, () -> count("SELECT count(*) FROM incoming_payment WHERE state = 'SETTLED' AND account_id = " + customer) == 5);
    }

    @Test
    void oneDiesInTheMiddleAndNothingIsLost() throws Exception {
        long payer = new EndToEndClient(clients.getFirst()).openAccount("100.00");
        long credited = bank.balance("B-1");
        JvmProcess dying = instances.getFirst();
        Thread killer = Thread.ofPlatform().start(() -> {
            Await.until(PATIENCE, () -> count("SELECT count(*) FROM payment WHERE payer_account_id = " + payer) > 10);
            dying.kill();
        });

        try {
            List<Answer> answers = atOnce(30, i -> {
                String key = UUID.randomUUID().toString();
                pause(i * 10);
                return untilAnswered(i, key, payer);
            });
            killer.join();
            assertThat(answers).extracting(Answer::id).doesNotHaveDuplicates().hasSize(30);
            // The one that is left finishes what the other had started.
            Await.until(PATIENCE, () -> count("SELECT count(*) FROM payment WHERE state = 'SETTLED' AND payer_account_id = " + payer) == 30);
        } finally {
            dying.start(Map.of());
            assertThat(dying.awaitReady(Duration.ofSeconds(60))).as("and it can come back").isTrue();
        }

        assertThat(paymentsOf(payer)).isEqualTo(30);
        assertThat(bank.balance("B-1") - credited).isEqualTo(3_000);
        assertThat(new EndToEndClient(clients.getFirst()).balance(payer)).isEqualTo("70.00");
    }

    /** As a careful client does: no answer means the same request again, to whichever instance answers. */
    private static Answer untilAnswered(int first, String key, long payer) {
        for (int attempt = 0; attempt < 100; attempt++) {
            try {
                Answer answer = offUs(clients.get((first + attempt) % 2), key, payer, "1.00");
                if (answer.status() == 202) {
                    return answer;
                }
            } catch (RestClientException e) {
                // No answer, or half of one: it may or may not have taken the payment.
            }
            pause(50);
        }
        throw new AssertionError("no answer to " + key);
    }

    private static Answer offUs(RestClient settle, String key, long payer, String amount) {
        return post(settle, key, Map.of("payerAccountId", payer, "amount", amount, "currency", "ZAR",
                "beneficiary", Map.of("bankCode", BANK, "accountNumber", "B-1", "name", "Bob")));
    }

    private static Answer instruct(RestClient settle, String messageId, String endToEndId, String account) {
        ResponseEntity<Map> response = settle.post().uri("/participants/{bank}/instructions", BANK).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("messageId", messageId, "endToEndId", endToEndId, "amount", "1.00", "currency", "ZAR", "debtorAgent", BANK,
                        "creditorAccount", account, "creditorAgent", "SETTLE")).retrieve().toEntity(Map.class);
        return new Answer(response.getStatusCode().value(), response.getBody());
    }

    private static Answer onUs(RestClient settle, long payer, long payee, String amount) {
        return post(settle, UUID.randomUUID().toString(),
                Map.of("payerAccountId", payer, "payeeAccountId", payee, "amount", amount, "currency", "ZAR"));
    }

    private static Answer post(RestClient settle, String key, Map<String, Object> body) {
        ResponseEntity<Map> response = settle.post().uri("/payments").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
        return new Answer(response.getStatusCode().value(), response.getBody());
    }

    private static List<Answer> atOnce(int requests, IntFunction<Answer> request) throws Exception {
        CyclicBarrier start = new CyclicBarrier(requests);
        List<Future<Answer>> running = new ArrayList<>();
        List<Answer> answers = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                int index = i;
                running.add(threads.submit(() -> {
                    start.await();
                    return request.apply(index);
                }));
            }
            for (Future<Answer> answer : running) {
                answers.add(answer.get());
            }
        }
        return answers;
    }

    private static long paymentsOf(long payer) {
        return count("SELECT count(*) FROM payment WHERE payer_account_id = " + payer);
    }

    private static long count(String sql) {
        return database.jdbc().sql(sql).query(Long.class).single();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
