package dev.settle.core.paymentswitch;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Sends one instruction to one participant over HTTP and classifies what happened. It never
 * throws for a delivery problem: every outcome becomes a {@link DeliveryResult} to record.
 */
@Component
public class ParticipantClient {

    private final HttpClient http;
    private final SwitchProperties properties;

    public ParticipantClient(SwitchProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder().connectTimeout(properties.requestTimeout()).build();
    }

    public DeliveryResult send(Participant participant, UUID messageId, String payload) {
        URI uri = URI.create(stripTrailingSlash(participant.baseUrl().toString()) + "/instructions");
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(properties.requestTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();
        long start = System.nanoTime();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            return status / 100 == 2
                    ? new DeliveryResult(messageId, DeliveryResult.Outcome.DELIVERED, status, elapsed(start), null)
                    : new DeliveryResult(messageId, DeliveryResult.Outcome.HTTP_ERROR, status, elapsed(start),
                            abbreviate(response.body()));
        } catch (HttpTimeoutException e) {
            // The participant may or may not have received it: the outcome is unknown, not failed.
            return new DeliveryResult(messageId, DeliveryResult.Outcome.TIMEOUT, null, elapsed(start), e.getMessage());
        } catch (IOException e) {
            return new DeliveryResult(messageId, DeliveryResult.Outcome.CONNECTION_ERROR, null, elapsed(start),
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DeliveryResult(messageId, DeliveryResult.Outcome.CONNECTION_ERROR, null, elapsed(start), "interrupted");
        }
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
