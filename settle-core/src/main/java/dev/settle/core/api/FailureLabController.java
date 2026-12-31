package dev.settle.core.api;

import dev.settle.core.payments.ResolutionProperties;
import dev.settle.core.paymentswitch.Participant;
import dev.settle.core.paymentswitch.ParticipantClient;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Simulation-only controls for the failure lab: make a simulated bank fail in a named way, and read
 * its books to see what it really paid. Payments never use this; they know only what the bank says.
 */
@RestController
@RequestMapping("/sim/banks/{code}")
@ConditionalOnProperty(name = "settle.simulation.endpoints-enabled", havingValue = "true", matchIfMissing = true)
class FailureLabController {

    enum Scenario { NORMAL, LOSE_ANSWER, STALL_ANSWER, LOSE_INSTRUCTION, DELIVER_LATE, CRASH_BANK, ANSWER_TWICE, CONTRADICT }

    record ScenarioRequest(Scenario scenario) {}

    record BankAccount(String account, long balanceMinorUnits) {}

    private final ParticipantRegistry participants;
    private final ResolutionProperties resolution;
    private final RestClient http;

    FailureLabController(ParticipantRegistry participants, ResolutionProperties resolution,
                         @Value("${settle.security.participant-token:}") String token) {
        this.participants = participants;
        this.resolution = resolution;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(2));
        this.http = RestClient.builder().requestFactory(factory)
                .defaultHeaders(headers -> {
                    if (token != null && !token.isBlank()) {
                        headers.set(ParticipantClient.TOKEN_HEADER, token);
                    }
                })
                .build();
    }

    /** Applies to every instruction the bank receives until it is changed. */
    @PutMapping("/scenario")
    ResponseEntity<Void> scenario(@PathVariable String code, @RequestBody ScenarioRequest request) {
        if (request.scenario() == null) {
            throw new BadRequestException("scenario is required");
        }
        Participant bank = bank(code);
        try {
            http.put().uri(bank.baseUrl() + "/admin/behaviour").contentType(MediaType.APPLICATION_JSON)
                    .body(behaviour(request.scenario())).retrieve().toBodilessEntity();
        } catch (RestClientException e) {
            throw new BankUnavailableException(code + " does not answer");
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/accounts/{account}")
    BankAccount account(@PathVariable String code, @PathVariable String account) {
        Participant bank = bank(code);
        try {
            return http.get().uri(bank.baseUrl() + "/accounts/{account}", account).retrieve().body(BankAccount.class);
        } catch (RestClientException e) {
            throw new BankUnavailableException(code + " does not answer about account " + account);
        }
    }

    private Participant bank(String code) {
        return participants.find(code).orElseThrow(() -> new NotFoundException("No bank " + code));
    }

    /** The simulator's settings for a scenario. See docs/design/failure-handling.md. */
    private Map<String, Object> behaviour(Scenario scenario) {
        return switch (scenario) {
            case NORMAL -> Map.of();
            case LOSE_ANSWER -> Map.of("instructionFault", "WITHHOLD_ACK", "reportCopies", 0);
            // Held for longer than Settle needs to find out, so the payment ends while the answer is still open.
            case STALL_ANSWER -> Map.of("instructionFault", "STALL_ANSWER", "holdMillis", 30_000, "reportCopies", 0);
            case LOSE_INSTRUCTION -> Map.of("instructionFault", "LOSE");
            case DELIVER_LATE -> Map.of("instructionFault", "ARRIVE_LATE",
                    "holdMillis", resolution.instructionLifetime().plusSeconds(2).toMillis());
            case CRASH_BANK -> Map.of("instructionFault", "CRASH_AFTER_PROCESSING");
            case ANSWER_TWICE -> Map.of("reportCopies", 2);
            case CONTRADICT -> Map.of("contradictReport", true);
        };
    }
}
