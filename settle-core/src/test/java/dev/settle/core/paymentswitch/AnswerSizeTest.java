package dev.settle.core.paymentswitch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

/** Settle reads a bank's answer up to a limit and no further, whether or not the bank announces its size. */
class AnswerSizeTest {

    static final UUID MESSAGE = UUID.fromString("7b0c1f6e-3c0a-4a57-9a53-0c9d2d1f0a11");
    static final int ANSWER_LIMIT = 1_000;
    static final int STATEMENT_LIMIT = 5_000;

    HttpServer server;
    Participant bank;
    ParticipantClient client;
    volatile int status = 200;
    volatile byte[] body;
    volatile boolean announced;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status, announced ? body.length : 0); // 0: chunked, without a size
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        bank = new Participant("BANK", "Bank", URI.create("http://localhost:" + server.getAddress().getPort()));
        var properties = new SwitchProperties("SETTLE", List.of(), Duration.ofSeconds(5),
                DataSize.ofBytes(ANSWER_LIMIT), DataSize.ofBytes(STATEMENT_LIMIT));
        client = new ParticipantClient(properties, JsonMapper.builder().build(), new ParticipantTokens(properties, ""),
                ObservationRegistry.NOOP);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anEnquiryIsAnsweredUpToTheLimitAndNotBeyond(boolean announced) {
        this.announced = announced;
        for (int size : new int[] {ANSWER_LIMIT - 1, ANSWER_LIMIT}) {
            body = padded(report(), size);
            assertThat(client.enquire(bank, MESSAGE).outcome()).as("%d bytes", size).isEqualTo(EnquiryResult.Outcome.ANSWERED);
        }
        body = padded(report(), ANSWER_LIMIT + 1);

        EnquiryResult result = client.enquire(bank, MESSAGE);

        assertThat(result.outcome()).isEqualTo(EnquiryResult.Outcome.TOO_LARGE);
        assertThat(result.httpStatus()).as("an incomplete answer has no status").isNull();
        assertThat(result.report()).isNull();
        assertThat(result.detail()).contains(ANSWER_LIMIT + " bytes");
    }

    /** "I never received it" is what a refund rests on. It must not be believed from half an answer. */
    @Test
    void aNotReceivedAnswerThatIsTooLargeIsNoEvidence() {
        status = 404;
        body = padded("{\"originalMessageId\":\"" + MESSAGE + "\"}", ANSWER_LIMIT);
        assertThat(client.enquire(bank, MESSAGE).outcome()).isEqualTo(EnquiryResult.Outcome.NOT_RECEIVED);
        body = padded("{\"originalMessageId\":\"" + MESSAGE + "\"}", ANSWER_LIMIT + 1);
        assertThat(client.enquire(bank, MESSAGE).outcome()).isEqualTo(EnquiryResult.Outcome.TOO_LARGE);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anInstructionIsAcknowledgedUpToTheLimitAndNotBeyond(boolean announced) {
        this.announced = announced;
        status = 202;
        body = new byte[ANSWER_LIMIT];
        assertThat(client.send(bank, MESSAGE, "{}").outcome()).isEqualTo(DeliveryResult.Outcome.DELIVERED);
        body = new byte[ANSWER_LIMIT + 1];
        DeliveryResult result = client.send(bank, MESSAGE, "{}");
        assertThat(result.outcome()).isEqualTo(DeliveryResult.Outcome.TOO_LARGE);
        assertThat(result.httpStatus()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStatementIsReadWholeOrNotAtAll(boolean announced) {
        this.announced = announced;
        for (int size : new int[] {STATEMENT_LIMIT - 1, STATEMENT_LIMIT}) {
            body = padded(statement(), size);
            StatementResult result = ask();
            assertThat(result.problem()).as("%d bytes", size).isEqualTo(StatementResult.Problem.NONE);
            assertThat(result.statement().statementId()).isEqualTo("S-1");
            assertThat(result.payload()).hasSize(size);
        }
        // Complete and valid within the limit, so a truncated reading would look like a good statement.
        body = padded(statement(), STATEMENT_LIMIT + 1);

        StatementResult result = ask();

        assertThat(result.statement()).isNull();
        assertThat(result.payload()).isNull();
        assertThat(result.problem()).isEqualTo(StatementResult.Problem.TOO_LARGE);
        assertThat(result.detail()).contains(STATEMENT_LIMIT + " bytes");
    }

    /** The limit holds while the answer arrives: a bank that never stops sending is cut off long before the deadline. */
    @Test
    void aBankThatNeverStopsSendingIsCutOff() throws Exception {
        AtomicLong sent = new AtomicLong();
        CompletableFuture<Void> closed = new CompletableFuture<>();
        server.removeContext("/");
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            byte[] block = new byte[8_192];
            try (OutputStream out = exchange.getResponseBody()) {
                while (sent.addAndGet(block.length) < 500_000_000) {
                    out.write(block);
                }
            } catch (IOException e) {
                closed.complete(null); // Settle closed the connection
            }
        });
        long started = System.nanoTime();

        StatementResult result = ask();

        assertThat(result.problem()).isEqualTo(StatementResult.Problem.TOO_LARGE);
        assertThat(result.detail()).contains(STATEMENT_LIMIT + " bytes");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
        closed.get(5, TimeUnit.SECONDS);
        assertThat(sent.get()).as("bytes the bank could send, most of them into the network's buffers").isLessThan(50_000_000);
    }

    @Test
    void theNextCallWorksAfterAnAnswerThatWasTooLarge() {
        body = padded(report(), 100_000);
        assertThat(client.enquire(bank, MESSAGE).outcome()).isEqualTo(EnquiryResult.Outcome.TOO_LARGE);
        body = report().getBytes(StandardCharsets.UTF_8);
        assertThat(client.enquire(bank, MESSAGE).outcome()).isEqualTo(EnquiryResult.Outcome.ANSWERED);
    }

    private StatementResult ask() {
        return client.statement(bank, Currency.getInstance("ZAR"), Instant.parse("2032-02-09T15:00:00Z"),
                Instant.parse("2032-02-10T15:00:00Z"));
    }

    private static String report() {
        return """
                {"messageId":"R-1","originalMessageId":"%s","originalEndToEndId":"E-1","transactionStatus":"ACSC"}""".formatted(MESSAGE);
    }

    private static String statement() {
        return """
                {"statementId":"S-1","servicer":"BANK","currency":"ZAR","fromDateTime":"2032-02-09T15:00:00Z",\
                "toDateTime":"2032-02-10T15:00:00Z","numberOfEntries":0,"sum":"0.00","entries":[]}""";
    }

    /** Spaces after a JSON document do not change it. */
    private static byte[] padded(String json, int size) {
        return (json + " ".repeat(size - json.length())).getBytes(StandardCharsets.UTF_8);
    }
}
