package dev.settle.core.simulation;

import dev.settle.core.paymentswitch.Participant;
import dev.settle.core.paymentswitch.ParticipantTokens;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.Function;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * The simulated banks' back doors: their faults and their own books. Payments never use this; they know
 * only what the bank says.
 */
@Component
public class SimulatedBanks {

    /**
     * @param keepsBooks whether the bank still knows its payments after a restart
     * @param booksSince since when it knows all of them
     * @param profile what the bank is usually like, for example RELIABLE or SLOW
     * @param asUsual false while it has been asked to fail; null from a bank that does not say
     */
    public record About(String bankCode, boolean keepsBooks, Instant booksSince, String profile, Boolean asUsual) {}

    private record Credits(long credits) {}

    private final ParticipantTokens tokens;
    private final RestClient http;

    SimulatedBanks(ParticipantTokens tokens) {
        this.tokens = tokens;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(2));
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    /** Applies to every instruction the bank receives until it is changed. */
    public void behave(Participant bank, Map<String, Object> behaviour) {
        call(bank, client -> client.put().uri("/admin/behaviour").contentType(MediaType.APPLICATION_JSON).body(behaviour)
                .retrieve().toBodilessEntity());
    }

    public void behaveAsUsual(Participant bank) {
        call(bank, client -> client.delete().uri("/admin/behaviour").retrieve().toBodilessEntity());
    }

    /** Applies only to payments with this reference, and for a quarter of an hour. */
    void behave(Participant bank, String reference, Map<String, Object> behaviour) {
        call(bank, client -> client.put().uri("/admin/behaviour/references/{reference}", reference)
                .contentType(MediaType.APPLICATION_JSON).body(behaviour).retrieve().toBodilessEntity());
    }

    public About about(Participant bank) {
        return call(bank, client -> client.get().uri("/about").retrieve().body(About.class));
    }

    /** How often the bank's own books say that it credited the payment. */
    long timesCredited(Participant bank, String endToEndId) {
        return call(bank, client -> client.get().uri("/credits/{id}", endToEndId).retrieve().body(Credits.class)).credits();
    }

    /** A call to the bank. What it refuses is passed on, and everything else means that it is not there. */
    public <T> T call(Participant bank, Function<RestClient, T> work) {
        String token = tokens.of(bank.code());
        RestClient client = http.mutate().baseUrl(bank.baseUrl().toString()).defaultHeaders(headers -> {
            if (!token.isBlank()) {
                headers.set(ParticipantTokens.HEADER, token);
            }
        }).build();
        try {
            return work.apply(client);
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.NotFound e) {
            throw e;
        } catch (RestClientException e) {
            throw new BankUnavailableException(bank.code());
        }
    }
}
