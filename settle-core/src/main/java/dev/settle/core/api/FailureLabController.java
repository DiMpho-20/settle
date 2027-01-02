package dev.settle.core.api;

import dev.settle.core.payments.ResolutionProperties;
import dev.settle.core.paymentswitch.Participant;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.simulation.FailureLab;
import dev.settle.core.simulation.Scenario;
import dev.settle.core.simulation.SimulatedBanks;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Simulation-only controls for the console: make a simulated bank fail in a named way or send a
 * payment, and read its books to see what it really did. Payments never use this; they know only
 * what the bank says.
 */
@RestController
@RequestMapping("/sim/banks")
@ConditionalOnProperty(name = "settle.simulation.endpoints-enabled", havingValue = "true", matchIfMissing = true)
class FailureLabController {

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
    private final SimulatedBanks simulated;

    FailureLabController(ParticipantRegistry participants, ResolutionProperties resolution, SimulatedBanks simulated) {
        this.participants = participants;
        this.resolution = resolution;
        this.simulated = simulated;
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
        if (request.scenario() == Scenario.NORMAL) {
            simulated.behaveAsUsual(bank);
        } else {
            // A run of the lab has an outage of seconds. Here somebody decides when it is over.
            simulated.behave(bank, request.scenario() == Scenario.BANK_DOWN ? Map.of("instructionFault", "UNAVAILABLE", "enquiriesUnavailable", true)
                    : FailureLab.behaviour(request.scenario(), resolution.instructionLifetime()));
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{code}/accounts/{account}")
    BankAccount account(@PathVariable String code, @PathVariable String account) {
        try {
            return simulated.call(bank(code), client -> client.get().uri("/accounts/{account}", account).retrieve().body(BankAccount.class));
        } catch (HttpClientErrorException e) {
            throw new NotFoundException("No account " + account + " at " + code);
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
            return ResponseEntity.accepted().body(simulated.call(bank, client -> client.post().uri("/payments")
                    .contentType(MediaType.APPLICATION_JSON).body(request).retrieve().body(SentPayment.class)));
        } catch (HttpClientErrorException e) {
            throw new BadRequestException(code + " cannot send this payment");
        }
    }

    /** What the bank knows about a payment it sent. */
    @GetMapping("/{code}/payments/{messageId}")
    SentPayment sentPayment(@PathVariable String code, @PathVariable String messageId) {
        try {
            return simulated.call(bank(code), client -> client.get().uri("/payments/{id}", messageId).retrieve().body(SentPayment.class));
        } catch (HttpClientErrorException e) {
            throw new NotFoundException(code + " sent no payment " + messageId);
        }
    }

    private Participant bank(String code) {
        return participants.find(code).orElseThrow(() -> new NotFoundException("No bank " + code));
    }
}
