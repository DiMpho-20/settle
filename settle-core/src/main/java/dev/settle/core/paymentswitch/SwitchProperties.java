package dev.settle.core.paymentswitch;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Switch configuration: this institution's bank code and the participants it can route to.
 *
 * @param bankCode the home institution's own code, used as debtor agent on outgoing instructions
 * @param participants routing table entries, synced into the participant table at start-up
 * @param requestTimeout the longest a call to a participant may take, from connecting to the end of its answer
 */
@ConfigurationProperties("settle.switch")
public record SwitchProperties(String bankCode, List<ParticipantConfig> participants, Duration requestTimeout) {

    public SwitchProperties {
        bankCode = bankCode == null ? "SETTLE" : bankCode;
        participants = participants == null ? List.of() : List.copyOf(participants);
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(2) : requestTimeout;
    }

    public record ParticipantConfig(String code, String name, String baseUrl) {}
}
