package dev.settle.core.paymentswitch;

import dev.settle.core.paymentswitch.StatementResult.Problem;
import dev.settle.messages.BankStatement;
import dev.settle.messages.CorrelationId;
import dev.settle.messages.InstructionNotReceived;
import dev.settle.messages.PaymentStatusReport;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.transport.RequestReplySenderContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.util.Currency;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.MDC;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * Talks to one participant over HTTP and classifies what happened. It never throws for a
 * communication problem: every outcome becomes a result to record.
 */
@Component
public class ParticipantClient {

    private final HttpClient http;
    private final SwitchProperties properties;
    private final JsonMapper json;
    private final ParticipantTokens tokens;
    private final ObservationRegistry observations;

    public ParticipantClient(SwitchProperties properties, JsonMapper json, ParticipantTokens tokens,
                             ObservationRegistry observations) {
        this.properties = properties;
        this.json = json.rebuild()
                .addModule(new SimpleModule("bank text").addDeserializer(String.class, new PlainText()))
                .build();
        this.tokens = tokens;
        this.observations = observations;
        this.http = HttpClient.newBuilder().connectTimeout(properties.requestTimeout()).build();
    }

    /** Calls the participant's health check. Used only to keep a sleeping free-tier host awake. */
    public boolean ping(Participant participant) {
        Exchange exchange = exchange("ping", participant, properties.maxAnswerSize(), request(participant, "/actuator/health").GET());
        return exchange.failure() == Failure.NONE && exchange.status() != null && exchange.status() / 100 == 2;
    }

    /** Sends an instruction. Only a 2xx says anything certain: the participant has it. */
    public DeliveryResult send(Participant participant, UUID messageId, String payload) {
        Exchange exchange = exchange("instruction", participant, properties.maxAnswerSize(), request(participant, "/instructions")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload)));
        DeliveryResult.Outcome outcome = switch (exchange.failure()) {
            case TIMEOUT -> DeliveryResult.Outcome.TIMEOUT;
            case CONNECTION -> DeliveryResult.Outcome.CONNECTION_ERROR;
            case TOO_LARGE -> DeliveryResult.Outcome.TOO_LARGE;
            case NONE -> exchange.status() / 100 == 2 ? DeliveryResult.Outcome.DELIVERED : DeliveryResult.Outcome.HTTP_ERROR;
        };
        return new DeliveryResult(messageId, outcome, exchange.status(), exchange.durationMs(),
                outcome == DeliveryResult.Outcome.DELIVERED ? null : abbreviate(exchange.text()));
    }

    /** Asks what happened to an instruction. */
    public EnquiryResult enquire(Participant participant, UUID messageId) {
        Exchange exchange = exchange("enquiry", participant, properties.maxAnswerSize(),
                request(participant, "/instructions/" + messageId).GET());
        return switch (exchange.failure()) {
            case TIMEOUT -> unanswered(messageId, EnquiryResult.Outcome.TIMEOUT, exchange);
            case CONNECTION -> unanswered(messageId, EnquiryResult.Outcome.CONNECTION_ERROR, exchange);
            case TOO_LARGE -> unanswered(messageId, EnquiryResult.Outcome.TOO_LARGE, exchange);
            case NONE -> switch (exchange.status()) {
                case 200 -> answered(messageId, exchange);
                case 404 -> notReceived(messageId, exchange);
                default -> unanswered(messageId, EnquiryResult.Outcome.HTTP_ERROR, exchange);
            };
        };
    }

    /**
     * Asks for everything the participant booked in a period that is over. The answer is only
     * parsed here; whether it is what was asked for is for the caller to check.
     */
    public StatementResult statement(Participant participant, Currency currency, Instant from, Instant to) {
        Exchange exchange = exchange("statement", participant, properties.maxStatementSize(), request(participant,
                "/statements?currency=" + currency + "&from=" + from + "&to=" + to).GET());
        if (exchange.failure() != Failure.NONE) {
            return StatementResult.none(exchange.failure() == Failure.TOO_LARGE ? Problem.TOO_LARGE : Problem.NOT_SENT,
                    abbreviate(exchange.text()), null);
        }
        if (exchange.status() == 409) {
            return StatementResult.none(Problem.NOT_SENT, "not ready: the period is not over at the bank", null);
        }
        if (exchange.status() == 410) {
            return StatementResult.none(Problem.LOST, abbreviate(exchange.text()), exchange.text());
        }
        if (exchange.status() != 200) {
            return StatementResult.none(Problem.NOT_SENT, "HTTP " + exchange.status(), null);
        }
        try {
            return new StatementResult(Problem.NONE, null, read(exchange, BankStatement.class), exchange.text());
        } catch (JacksonException | IllegalArgumentException e) {
            return StatementResult.none(Problem.UNREADABLE, abbreviate("unreadable: " + e.getMessage()), exchange.text());
        }
    }

    private EnquiryResult answered(UUID messageId, Exchange exchange) {
        try {
            PaymentStatusReport report = read(exchange, PaymentStatusReport.class);
            if (messageId.toString().equals(report.originalMessageId())) {
                return new EnquiryResult(messageId, EnquiryResult.Outcome.ANSWERED, exchange.status(),
                        exchange.durationMs(), report.transactionStatus().name(), report, exchange.text());
            }
        } catch (JacksonException | IllegalArgumentException e) {
            // Falls through: an answer we cannot read is not evidence.
        }
        return unanswered(messageId, EnquiryResult.Outcome.INVALID_ANSWER, exchange);
    }

    /** A 404 counts only if the bank names the instruction; a wrong URL also produces a 404. */
    private EnquiryResult notReceived(UUID messageId, Exchange exchange) {
        try {
            var answer = read(exchange, InstructionNotReceived.class);
            if (messageId.toString().equals(answer.originalMessageId())) {
                return unanswered(messageId, EnquiryResult.Outcome.NOT_RECEIVED, exchange);
            }
        } catch (JacksonException | IllegalArgumentException e) {
            // Falls through, as above.
        }
        return unanswered(messageId, EnquiryResult.Outcome.INVALID_ANSWER, exchange);
    }

    /** The JSON {@code null} is valid and says nothing, so it is as unreadable as text that is no JSON. */
    private <T> T read(Exchange exchange, Class<T> type) {
        T answer = json.readValue(exchange.text(), type);
        if (answer == null) {
            throw new IllegalArgumentException("the answer is null");
        }
        return answer;
    }

    private static EnquiryResult unanswered(UUID messageId, EnquiryResult.Outcome outcome, Exchange exchange) {
        return new EnquiryResult(messageId, outcome, exchange.status(), exchange.durationMs(),
                abbreviate(exchange.text()), null, null);
    }

    private enum Failure { NONE, TIMEOUT, CONNECTION, TOO_LARGE }

    /** {@code text} is the response body, or a description of the failure. */
    private record Exchange(Failure failure, Integer status, long durationMs, String text) {}

    /** Makes the call as a step of the current trace, which the participant can continue. */
    private Exchange exchange(String operation, Participant participant, DataSize limit, HttpRequest.Builder request) {
        String correlationId = MDC.get(CorrelationId.LOG_KEY);
        if (correlationId != null) {
            request.header(CorrelationId.HEADER, correlationId);
        }
        var context = new RequestReplySenderContext<HttpRequest.Builder, Exchange>(HttpRequest.Builder::setHeader);
        context.setCarrier(request);
        context.setRemoteServiceName(participant.code());
        Observation call = Observation.createNotStarted("settle.participant.call", () -> context, observations)
                .contextualName(operation + " to " + participant.code())
                .lowCardinalityKeyValue("operation", operation)
                .lowCardinalityKeyValue("bank", participant.code());
        return call.observe(() -> {
            Exchange exchange = exchange(request.build(), limit);
            context.setResponse(exchange);
            call.lowCardinalityKeyValue("result", exchange.failure() == Failure.NONE
                    ? "HTTP_" + exchange.status() : exchange.failure().name());
            return exchange;
        });
    }

    /**
     * One call with one deadline, from connecting to the last byte of the answer. The JDK's own
     * request timeout ends when the headers arrive, so a bank that stops halfway through its answer
     * would hold the caller for as long as the connection stays open. An answer that is not complete
     * in time, or is larger than {@code limit}, counts as no answer, whatever its status said. See ADR-0013.
     */
    private Exchange exchange(HttpRequest request, DataSize limit) {
        long start = System.nanoTime();
        CompletableFuture<HttpResponse<String>> call = http.sendAsync(request,
                LimitedBody.of(HttpResponse.BodyHandlers.ofString(), limit));
        try {
            HttpResponse<String> response = call.get(properties.requestTimeout().toNanos(), TimeUnit.NANOSECONDS);
            return new Exchange(Failure.NONE, response.statusCode(), elapsed(start), response.body());
        } catch (TimeoutException e) {
            return new Exchange(Failure.TIMEOUT, null, elapsed(start),
                    "no complete answer within " + properties.requestTimeout().toMillis() + " ms");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (NestedExceptionUtils.getMostSpecificCause(cause) instanceof LimitedBody.TooLargeException tooLarge) {
                return new Exchange(Failure.TOO_LARGE, null, elapsed(start), tooLarge.getMessage());
            }
            Failure failure = cause instanceof HttpTimeoutException ? Failure.TIMEOUT : Failure.CONNECTION;
            return new Exchange(failure, null, elapsed(start), cause.getClass().getSimpleName() + ": " + cause.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Exchange(Failure.CONNECTION, null, elapsed(start), "interrupted");
        } finally {
            call.cancel(true); // closes the connection if the call is still going; otherwise does nothing
        }
    }

    private HttpRequest.Builder request(Participant participant, String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create(stripTrailingSlash(participant.baseUrl().toString()) + path));
        // A participant reachable from the internet only answers callers that know the shared secret.
        String token = tokens.of(participant.code());
        if (!token.isBlank()) {
            request.header(ParticipantTokens.HEADER, token);
        }
        return request;
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String abbreviate(String body) {
        if (body == null) {
            return null;
        }
        String text = body.length() <= 500 ? body : body.substring(0, 500);
        return text.replace('\0', '\uFFFD'); // PostgreSQL cannot store NUL
    }
}
