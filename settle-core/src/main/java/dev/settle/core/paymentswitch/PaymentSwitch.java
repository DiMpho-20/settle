package dev.settle.core.paymentswitch;

import dev.settle.core.faults.FaultPoints;
import dev.settle.messages.CreditTransferInstruction;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Routes an instruction to the beneficiary's bank: store it with a stable message id, send it,
 * record the attempt. It knows nothing about the ledger or payment states; the caller decides
 * what a delivery means.
 */
@Component
public class PaymentSwitch {

    private static final Logger log = LoggerFactory.getLogger(PaymentSwitch.class);

    private final ParticipantRegistry participants;
    private final InstructionLog instructions;
    private final InboundMessageLog inbound;
    private final ParticipantClient client;
    private final JsonMapper json;
    private final SwitchProperties properties;
    private final FaultPoints faults;

    public PaymentSwitch(ParticipantRegistry participants, InstructionLog instructions,
                         InboundMessageLog inbound, ParticipantClient client, JsonMapper json,
                         SwitchProperties properties, FaultPoints faults) {
        this.participants = participants;
        this.instructions = instructions;
        this.inbound = inbound;
        this.client = client;
        this.json = json;
        this.properties = properties;
        this.faults = faults;
    }

    /**
     * Sends the payment's instruction to {@code participantCode}. The first call builds the
     * instruction with a new message id and stores it; later calls resend the stored one, so
     * the participant always sees the same message id for the same payment.
     */
    public DeliveryResult dispatch(UUID paymentId, String participantCode,
                                   Function<UUID, CreditTransferInstruction> build) {
        Participant participant = participants.find(participantCode)
                .orElseThrow(() -> new IllegalArgumentException("unknown participant " + participantCode));
        StoredInstruction stored = instructions.forPayment(paymentId).orElseGet(() -> {
            UUID messageId = UUID.randomUUID();
            CreditTransferInstruction instruction = build.apply(messageId);
            return instructions.storeOnce(new StoredInstruction(messageId, paymentId, participantCode,
                    json.writeValueAsString(instruction), instruction.expiryDateTime()));
        });
        DeliveryResult result = client.send(participant, stored.messageId(), stored.payload());
        faults.reach(FaultPoints.Point.AFTER_SEND);
        instructions.recordAttempt(result);
        if (result.delivered()) {
            log.info("Instruction {} for payment {} delivered to {}", stored.messageId(), paymentId, participantCode);
        } else {
            log.warn("Instruction {} for payment {} to {} failed: {} {}", stored.messageId(), paymentId,
                    participantCode, result.outcome(), result.detail());
        }
        return result;
    }

    /**
     * Asks the payment's bank what happened to its instruction and records the attempt. Empty if no
     * instruction exists, so there is nothing to ask about.
     *
     * @param askedAt when the question was put, recorded with its answer
     */
    public Optional<EnquiryResult> enquire(UUID paymentId, Instant askedAt) {
        return instructions.forPayment(paymentId).map(stored -> {
            Participant participant = participants.find(stored.participantCode()).orElseThrow();
            EnquiryResult result = client.enquire(participant, stored.messageId());
            instructions.recordEnquiry(result, askedAt);
            log.info("Enquiry about instruction {} for payment {} to {}: {} {}", stored.messageId(), paymentId,
                    stored.participantCode(), result.outcome(), result.detail());
            return result;
        });
    }

    /** The longest one send or enquiry can take. */
    public Duration requestTimeout() {
        return properties.requestTimeout();
    }

    public boolean hasInstruction(UUID paymentId) {
        return instructions.forPayment(paymentId).isPresent();
    }

    /** The code of the bank the payment's instruction went to. */
    public String participantOf(UUID paymentId) {
        return instructions.forPayment(paymentId).orElseThrow().participantCode();
    }

    /** When the bank must stop accepting the payment's instruction; empty if it never has to. */
    public Optional<Instant> expiryOf(UUID paymentId) {
        return instructions.forPayment(paymentId).map(StoredInstruction::expiresAt);
    }

    /** Whether the bank has ever shown that it has the payment's instruction: by acknowledging it or reporting on it. */
    public boolean wasReceived(UUID paymentId) {
        return deliveryOf(paymentId).filter(outcome -> outcome == DeliveryResult.Outcome.DELIVERED).isPresent()
                || inbound.anyAbout(paymentId);
    }

    /** DELIVERED if any attempt was, otherwise the outcome of the latest one; empty if none was made. */
    public Optional<DeliveryResult.Outcome> deliveryOf(UUID paymentId) {
        return instructions.forPayment(paymentId).flatMap(stored -> {
            var attempts = instructions.attempts(stored.messageId());
            return attempts.stream().filter(DeliveryResult::delivered).findFirst()
                    .or(() -> attempts.isEmpty() ? Optional.empty() : Optional.of(attempts.getLast()))
                    .map(DeliveryResult::outcome);
        });
    }

    public Optional<EnquiryResult.Outcome> lastEnquiryAbout(UUID paymentId) {
        return instructions.forPayment(paymentId).map(stored -> instructions.enquiries(stored.messageId()))
                .filter(outcomes -> !outcomes.isEmpty()).map(List::getLast);
    }
}
