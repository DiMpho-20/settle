package dev.settle.core.api;

import dev.settle.core.payments.ResolutionProperties;
import dev.settle.core.paymentswitch.Participant;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.paymentswitch.ParticipantTokens;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Simulation-only controls for the failure lab: make a simulated bank fail in a named way or send
 * a payment, and read
 * its books to see what it really paid. Payments never use this; they know only what the bank says.
 */
@RestController
@RequestMapping("/sim/banks")
@ConditionalOnProperty(name = "settle.simulation.endpoints-enabled", havingValue = "true", matchIfMissing = true)
class FailureLabController {

    enum Scenario { NORMAL, LOSE_ANSWER, STALL_ANSWER, LOSE_INSTRUCTION, DELIVER_LATE, CRASH_BANK, ANSWER_TWICE, CONTRADICT }

    record ScenarioRequest(Scenario scenario) {}

    record Bank(String code, String name) {}

    /**
     * A payment that a customer of the bank makes to {@code creditorAccount} at Settle.
     *
     * @param endToEndId the bank's reference; the same one twice is one payment to Settle
     * @param copies how often the bank sends the message at the same time
     * @param answersLost how many of Settle's answers the bank never gets
     * @param lifetimeMillis how long Settle may credit it; 0 makes it arrive too late
     */
    record PaymentToSettle(String creditorAccount, String amount, String debtorName, String reference, String endToEndId, Integer copies,
                           Integer answersLost, Long lifetimeMillis) {}

    /** @param state SENT until the bank knows the outcome, then CREDITED, REJECTED or NOT_RECEIVED */
    record SentPayment(String messageId, String endToEndId, String state, String reason) {}

    record BankAccount(String account, long balanceMinorUnits) {}

    private static final int MAX_COPIES = 20;

    private final ParticipantRegistry participants;
    private final ResolutionProperties resolution;
    private final ParticipantTokens tokens;
    private final RestClient http;

    FailureLabController(ParticipantRegistry participants, ResolutionProperties resolution, ParticipantTokens tokens) {
        this.participants = participants;
        this.resolution = resolution;
        this.tokens = tokens;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(2));
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    @GetMapping
    List<Bank> banks() {
        return participants.all().stream().map(bank -> new Bank(bank.code(), bank.name())).toList();
    }

    /** Applies to every instruction the bank receives until it is changed. */
    @PutMapping("/{code}/scenario")
    ResponseEntity<Void> scenario(@PathVariable String code, @RequestBody ScenarioRequest request) {
        if (request.scenario() == null) {
            throw new BadRequestException("scenario is required");
        }
        Participant bank = bank(code);
        try {
            if (request.scenario() == Scenario.NORMAL) {
                http.delete().uri(bank.baseUrl() + "/admin/behaviour").headers(tokenOf(bank)).retrieve().toBodilessEntity();
            } else {
                http.put().uri(bank.baseUrl() + "/admin/behaviour").headers(tokenOf(bank)).contentType(MediaType.APPLICATION_JSON)
                        .body(behaviour(request.scenario())).retrieve().toBodilessEntity();
            }
        } catch (RestClientException e) {
            throw new BankUnavailableException(code + " does not answer");
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{code}/accounts/{account}")
    BankAccount account(@PathVariable String code, @PathVariable String account) {
        Participant bank = bank(code);
        try {
            return http.get().uri(bank.baseUrl() + "/accounts/{account}", account).headers(tokenOf(bank)).retrieve().body(BankAccount.class);
        } catch (RestClientException e) {
            throw new BankUnavailableException(code + " does not answer about account " + account);
        }
    }

    /** Makes the bank send a payment. It does that by itself after this answer, see {@link #sentPayment}. */
    @PostMapping("/{code}/payments")
    ResponseEntity<SentPayment> pay(@PathVariable String code, @RequestBody PaymentToSettle request) {
        Participant bank = bank(code);
        if (request.copies() != null && (request.copies() < 1 || request.copies() > MAX_COPIES)) {
            throw new BadRequestException("copies must be between 1 and " + MAX_COPIES);
        }
        try {
            return ResponseEntity.accepted().body(http.post().uri(bank.baseUrl() + "/payments").headers(tokenOf(bank))
                    .contentType(MediaType.APPLICATION_JSON).body(request).retrieve().body(SentPayment.class));
        } catch (HttpClientErrorException.BadRequest e) {
            throw new BadRequestException(code + " cannot send this payment");
        } catch (RestClientException e) {
            throw new BankUnavailableException(code + " does not answer");
        }
    }

    /** What the bank knows about a payment it sent. */
    @GetMapping("/{code}/payments/{messageId}")
    SentPayment sentPayment(@PathVariable String code, @PathVariable String messageId) {
        Participant bank = bank(code);
        try {
            return http.get().uri(bank.baseUrl() + "/payments/{id}", messageId).headers(tokenOf(bank)).retrieve().body(SentPayment.class);
        } catch (HttpClientErrorException.NotFound e) {
            throw new NotFoundException(code + " sent no payment " + messageId);
        } catch (RestClientException e) {
            throw new BankUnavailableException(code + " does not answer");
        }
    }

    private Consumer<HttpHeaders> tokenOf(Participant bank) {
        String token = tokens.of(bank.code());
        return headers -> {
            if (!token.isBlank()) {
                headers.set(ParticipantTokens.HEADER, token);
            }
        };
    }

    private Participant bank(String code) {
        return participants.find(code).orElseThrow(() -> new NotFoundException("No bank " + code));
    }

    /** The simulator's settings for a scenario. See docs/design/failure-handling.md. */
    private Map<String, Object> behaviour(Scenario scenario) {
        return switch (scenario) {
            case NORMAL -> throw new IllegalArgumentException("not a failure");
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
