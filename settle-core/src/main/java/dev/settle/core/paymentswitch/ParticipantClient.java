package dev.settle.core.paymentswitch;

import dev.settle.messages.BankStatement;
import dev.settle.messages.InstructionNotReceived;
import dev.settle.messages.PaymentStatusReport;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.util.Currency;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Talks to one participant over HTTP and classifies what happened. It never throws for a
 * communication problem: every outcome becomes a result to record.
 */
@Component
public class ParticipantClient {

    /** Same header the participants use towards Settle; see ParticipantAuthentication. */
    public static final String TOKEN_HEADER = "Settle-Participant-Token";

    private final HttpClient http;
    private final SwitchProperties properties;
    private final JsonMapper json;
    private final String token;

    public ParticipantClient(SwitchProperties properties, JsonMapper json,
                             @Value("${settle.security.participant-token:}") String token) {
        this.properties = properties;
        this.json = json;
        this.token = token == null ? "" : token;
        this.http = HttpClient.newBuilder().connectTimeout(properties.requestTimeout()).build();
    }

    /** Calls the participant's health check. Used only to keep a sleeping free-tier host awake. */
    public boolean ping(Participant participant) {
        Exchange exchange = exchange(request(participant, "/actuator/health").GET().build());
        return exchange.failure() == Failure.NONE && exchange.status() != null && exchange.status() / 100 == 2;
    }

    /** Sends an instruction. Only a 2xx says anything certain: the participant has it. */
    public DeliveryResult send(Participant participant, UUID messageId, String payload) {
        Exchange exchange = exchange(request(participant, "/instructions")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build());
        DeliveryResult.Outcome outcome = switch (exchange.failure()) {
            case TIMEOUT -> DeliveryResult.Outcome.TIMEOUT;
            case CONNECTION -> DeliveryResult.Outcome.CONNECTION_ERROR;
            case NONE -> exchange.status() / 100 == 2 ? DeliveryResult.Outcome.DELIVERED : DeliveryResult.Outcome.HTTP_ERROR;
        };
        return new DeliveryResult(messageId, outcome, exchange.status(), exchange.durationMs(),
                outcome == DeliveryResult.Outcome.DELIVERED ? null : abbreviate(exchange.text()));
    }

    /** Asks what happened to an instruction. */
    public EnquiryResult enquire(Participant participant, UUID messageId) {
        Exchange exchange = exchange(request(participant, "/instructions/" + messageId).GET().build());
        return switch (exchange.failure()) {
            case TIMEOUT -> unanswered(messageId, EnquiryResult.Outcome.TIMEOUT, exchange);
            case CONNECTION -> unanswered(messageId, EnquiryResult.Outcome.CONNECTION_ERROR, exchange);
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
        Exchange exchange = exchange(request(participant,
                "/statements?currency=" + currency + "&from=" + from + "&to=" + to).GET().build());
        if (exchange.failure() != Failure.NONE) {
            return StatementResult.none(exchange.failure() == Failure.TIMEOUT ? "no answer in time" : exchange.text());
        }
        if (exchange.status() == 409) {
            return StatementResult.none("not ready: the period is not over at the bank");
        }
        if (exchange.status() != 200) {
            return StatementResult.none("HTTP " + exchange.status());
        }
        try {
            return new StatementResult(json.readValue(exchange.text(), BankStatement.class), exchange.text(), null);
        } catch (JacksonException | IllegalArgumentException | NullPointerException e) {
            return StatementResult.none("unreadable: " + abbreviate(e.getMessage()));
        }
    }

    private EnquiryResult answered(UUID messageId, Exchange exchange) {
        try {
            PaymentStatusReport report = json.readValue(exchange.text(), PaymentStatusReport.class);
            if (messageId.toString().equals(report.originalMessageId())) {
                return new EnquiryResult(messageId, EnquiryResult.Outcome.ANSWERED, exchange.status(),
                        exchange.durationMs(), report.transactionStatus().name(), report, exchange.text());
            }
        } catch (JacksonException | IllegalArgumentException | NullPointerException e) {
            // Falls through: an answer we cannot read is not evidence.
        }
        return unanswered(messageId, EnquiryResult.Outcome.INVALID_ANSWER, exchange);
    }

    /** A 404 counts only if the bank names the instruction; a wrong URL also produces a 404. */
    private EnquiryResult notReceived(UUID messageId, Exchange exchange) {
        try {
            var answer = json.readValue(exchange.text(), InstructionNotReceived.class);
            if (messageId.toString().equals(answer.originalMessageId())) {
                return unanswered(messageId, EnquiryResult.Outcome.NOT_RECEIVED, exchange);
            }
        } catch (JacksonException | IllegalArgumentException | NullPointerException e) {
            // Falls through, as above.
        }
        return unanswered(messageId, EnquiryResult.Outcome.INVALID_ANSWER, exchange);
    }

    private static EnquiryResult unanswered(UUID messageId, EnquiryResult.Outcome outcome, Exchange exchange) {
        return new EnquiryResult(messageId, outcome, exchange.status(), exchange.durationMs(),
                abbreviate(exchange.text()), null, null);
    }

    private enum Failure { NONE, TIMEOUT, CONNECTION }

    /** {@code text} is the response body, or a description of the failure. */
    private record Exchange(Failure failure, Integer status, long durationMs, String text) {}

    private Exchange exchange(HttpRequest request) {
        long start = System.nanoTime();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new Exchange(Failure.NONE, response.statusCode(), elapsed(start), response.body());
        } catch (HttpTimeoutException e) {
            return new Exchange(Failure.TIMEOUT, null, elapsed(start), e.getMessage());
        } catch (IOException e) {
            return new Exchange(Failure.CONNECTION, null, elapsed(start), e.getClass().getSimpleName() + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Exchange(Failure.CONNECTION, null, elapsed(start), "interrupted");
        }
    }

    private HttpRequest.Builder request(Participant participant, String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create(stripTrailingSlash(participant.baseUrl().toString()) + path))
                .timeout(properties.requestTimeout());
        // A participant reachable from the internet only answers callers that know the shared secret.
        if (!token.isBlank()) {
            request.header(TOKEN_HEADER, token);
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
        return body == null || body.length() <= 500 ? body : body.substring(0, 500);
    }
}
