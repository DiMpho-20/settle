package dev.settle.core.observability;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import dev.settle.core.faults.FaultPoints.Point;
import dev.settle.core.payments.InstructionRelay;
import dev.settle.core.payments.PaymentResolver;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.SimulatedBankProcess;
import dev.settle.core.support.SimulatedCrashes;
import dev.settle.messages.CorrelationId;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Duration;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/**
 * O1: a payment can be followed through both applications, by its correlation id in the logs and
 * as one trace, even when the work is finished later by something else than what started it.
 */
@IntegrationTest
@AutoConfigureTracing
@Import(TraceabilityTest.Spans.class)
class TraceabilityTest {

    static final String BANK = "SIMTRACE";
    static final InMemorySpanExporter SPANS = InMemorySpanExporter.create();
    static SimulatedBankProcess bank;

    @TestConfiguration(proxyBeanMethods = false)
    static class Spans {
        @Bean
        SpanProcessor collectSpans() {
            return SimpleSpanProcessor.create(SPANS);
        }
    }

    record LogLine(String logger, String message, String correlationId, String traceId) {}

    @LocalServerPort int port;
    @Autowired ParticipantRegistry participants;
    @Autowired LedgerFixtures fixtures;
    @Autowired InstructionRelay relay;
    @Autowired PaymentResolver resolver;
    @Autowired SimulatedCrashes crashes;
    @Autowired MutableClock clock;

    final List<LogLine> logged = new CopyOnWriteArrayList<>();
    final AppenderBase<ILoggingEvent> collector = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            Map<String, String> context = event.getMDCPropertyMap();
            logged.add(new LogLine(event.getLoggerName(), event.getFormattedMessage(),
                    context.get(CorrelationId.LOG_KEY), context.get("traceId")));
        }
    };

    RestClient http;
    long alice;

    @BeforeEach
    void setUp() {
        if (bank == null) {
            bank = new SimulatedBankProcess(BANK, List.of("T-1"), null, "http://localhost:" + port).start();
        }
        bank.behave(Map.of());
        participants.upsert(BANK, "Simulated bank (traceability)", bank.url());
        http = RestClient.create("http://localhost:" + port);
        alice = fixtures.customer(Currency.getInstance("ZAR"), 100_000).id().value();
        // Starting the bank resets the logging system, so attach afterwards.
        collector.start();
        ((Logger) LoggerFactory.getLogger("dev.settle")).addAppender(collector);
        SPANS.reset();
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger("dev.settle")).detachAppender(collector);
        crashes.disarm();
        clock.reset();
    }

    @AfterAll
    static void stopBank() {
        bank.close();
        bank = null;
    }

    @Test
    void oneTraceAndOneCorrelationIdFollowThePaymentToTheBankAndBack() {
        String id = pay("order-4711", "T-1");
        awaitState(id, "CLEARED");

        assertEveryLineAbout(id, "order-4711");
        assertThat(logged).as("both applications logged under it").filteredOn(line -> "order-4711".equals(line.correlationId()))
                .extracting(LogLine::logger).anyMatch(name -> name.startsWith("dev.settle.core"))
                .anyMatch(name -> name.startsWith("dev.settle.simulator"));

        Await.until(() -> spanNames(traceOf(id)).contains("http post /participants/{code}/status-reports"));
        assertThat(spanNames(traceOf(id))).contains("http post /payments", "submit payment", "settle.outbox.attempt",
                "instruction to " + BANK, "http post /participants/{code}/status-reports");
    }

    @Test
    void workTakenOverAfterACrashStaysInTheTraceOfTheSubmission() {
        crashes.crashAt(Point.AFTER_ACCEPT_COMMIT);
        String id = pay("order-crash", "T-1");
        Await.until(crashes::happened);

        drain(); // what a restarted Settle does; it knows only what is in the database
        awaitState(id, "CLEARED");

        assertEveryLineAbout(id, "order-crash");
        assertThat(spanNames(traceOf(id))).contains("http post /payments", "settle.outbox.attempt", "instruction to " + BANK);
    }

    @Test
    void enquiriesBelongToThePaymentsTraceToo() {
        bank.behave(Map.of("reportCopies", 0));
        String id = pay("order-silent", "T-1");
        awaitState(id, "ROUTED");

        clock.advance(Duration.ofSeconds(31));
        resolver.sweep();

        awaitState(id, "CLEARED");
        assertEveryLineAbout(id, "order-silent");
        assertThat(spanNames(traceOf(id))).contains("settle.payment.enquiry", "enquiry to " + BANK);
    }

    @Test
    void aMissingOrUnusableCorrelationIdIsReplaced() {
        for (String sent : new String[] {null, "", "has spaces", "x".repeat(65), "a\"b"}) {
            ResponseEntity<Void> response = http.get().uri("/actuator/health").headers(headers -> {
                if (sent != null) {
                    headers.set(CorrelationId.HEADER, sent);
                }
            }).retrieve().toBodilessEntity();
            String used = response.getHeaders().getFirst(CorrelationId.HEADER);
            assertThat(UUID.fromString(used)).as("for <%s>", sent).isNotNull();
        }
    }

    private void drain() {
        while (relay.poll() > 0) {
            // Other tests leave events in the shared database; clear every due batch.
        }
    }

    private String pay(String correlationId, String account) {
        ResponseEntity<Map> response = http.post().uri("/payments")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header(CorrelationId.HEADER, correlationId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("payerAccountId", alice, "amount", "10.00", "currency", "ZAR",
                        "beneficiary", Map.of("bankCode", BANK, "accountNumber", account, "name", "Bob")))
                .retrieve().toEntity(Map.class);
        assertThat(response.getHeaders().getFirst(CorrelationId.HEADER)).isEqualTo(correlationId);
        assertThat(response.getBody()).containsEntry("correlationId", correlationId);
        return (String) response.getBody().get("id");
    }

    private void awaitState(String id, String state) {
        Await.until(() -> state.equals(http.get().uri("/payments/{id}", id).retrieve().body(Map.class).get("state")));
    }

    private void assertEveryLineAbout(String paymentId, String correlationId) {
        assertThat(logged).filteredOn(line -> line.message().contains(paymentId)).hasSizeGreaterThan(2)
                .allSatisfy(line -> {
                    assertThat(line.correlationId()).as(line.message()).isEqualTo(correlationId);
                    assertThat(line.traceId()).as(line.message()).isEqualTo(traceOf(paymentId));
                });
    }

    /** The trace of the request that submitted the payment, found by the payment's own log line. */
    private String traceOf(String paymentId) {
        return logged.stream().filter(line -> line.message().startsWith("Payment " + paymentId + " submitted"))
                .findFirst().orElseThrow().traceId();
    }

    private static List<String> spanNames(String traceId) {
        return SPANS.getFinishedSpanItems().stream().filter(span -> span.getTraceId().equals(traceId))
                .map(SpanData::getName).toList();
    }
}
