package dev.settle.core.paymentswitch;

import dev.settle.messages.CreditTransferInstruction;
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
    private final ParticipantClient client;
    private final JsonMapper json;

    public PaymentSwitch(ParticipantRegistry participants, InstructionLog instructions,
                         ParticipantClient client, JsonMapper json) {
        this.participants = participants;
        this.instructions = instructions;
        this.client = client;
        this.json = json;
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
            String payload = json.writeValueAsString(build.apply(messageId));
            return instructions.storeOnce(new StoredInstruction(messageId, paymentId, participantCode, payload));
        });
        DeliveryResult result = client.send(participant, stored.messageId(), stored.payload());
        instructions.recordAttempt(result);
        if (result.delivered()) {
            log.info("Instruction {} for payment {} delivered to {}", stored.messageId(), paymentId, participantCode);
        } else {
            log.warn("Instruction {} for payment {} to {} failed: {} {}", stored.messageId(), paymentId,
                    participantCode, result.outcome(), result.detail());
        }
        return result;
    }
}
