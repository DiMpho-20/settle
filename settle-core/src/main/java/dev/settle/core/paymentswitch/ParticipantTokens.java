package dev.settle.core.paymentswitch;

import dev.settle.core.paymentswitch.SwitchProperties.ParticipantConfig;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The secret Settle shares with each bank. Settle sends it with every call and expects it on every
 * request from the bank. Without it, anyone who can reach Settle could decide what became of a payment.
 *
 * <p>A bank can have a secret of its own. The common one is then not accepted from it, and its own one
 * is not accepted for any other bank, so no bank can speak for another.
 */
@Component
public class ParticipantTokens {

    public static final String HEADER = "Settle-Participant-Token";

    private final Map<String, String> own;
    private final String common;

    public ParticipantTokens(SwitchProperties properties, @Value("${settle.security.participant-token:}") String common) {
        this.own = properties.participants().stream().filter(bank -> bank.token() != null && !bank.token().isBlank())
                .collect(Collectors.toMap(ParticipantConfig::code, ParticipantConfig::token));
        this.common = common == null ? "" : common;
    }

    /** What Settle sends to the bank and expects from it. Empty if neither side checks. */
    public String of(String participantCode) {
        return participantCode == null ? common : own.getOrDefault(participantCode, common);
    }

    /** True if the bank has no secret, or this is it (compared in constant time). */
    public boolean accepts(String participantCode, String presented) {
        String expected = of(participantCode);
        return expected.isEmpty() || presented != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8));
    }
}
