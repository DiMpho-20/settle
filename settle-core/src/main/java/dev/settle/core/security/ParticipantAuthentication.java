package dev.settle.core.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.stereotype.Component;

/**
 * Checks the shared secret that participant banks send with their status reports. Without it,
 * anyone who can reach Settle could clear or reverse a payment.
 */
@Component
public class ParticipantAuthentication {

    public static final String HEADER = "Settle-Participant-Token";

    private final byte[] token;

    public ParticipantAuthentication(SecuritySettings settings) {
        this.token = settings.participantToken().getBytes(StandardCharsets.UTF_8);
    }

    /** True if no token is configured, or the presented one matches (compared in constant time). */
    public boolean accepts(String presented) {
        if (token.length == 0) {
            return true;
        }
        return presented != null && MessageDigest.isEqual(token, presented.getBytes(StandardCharsets.UTF_8));
    }
}
