package dev.settle.core.paymentswitch;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Switch configuration: this institution's bank code and the participants it can route to.
 *
 * @param bankCode the home institution's own code, used as debtor agent on outgoing instructions
 * @param participants routing table entries, synced into the participant table at start-up
 * @param requestTimeout the longest a call to a participant may take, from connecting to the end of its answer
 * @param maxAnswerSize the largest answer to an instruction or an enquiry that Settle reads
 * @param maxStatementSize the largest statement that Settle reads
 */
@ConfigurationProperties("settle.switch")
public record SwitchProperties(String bankCode, List<ParticipantConfig> participants, Duration requestTimeout,
                               DataSize maxAnswerSize, DataSize maxStatementSize) {

    public SwitchProperties {
        bankCode = bankCode == null ? "SETTLE" : bankCode;
        participants = participants == null ? List.of()
                : participants.stream().filter(bank -> bank.baseUrl() != null && !bank.baseUrl().isBlank()).toList();
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(2) : requestTimeout;
        maxAnswerSize = maxAnswerSize == null ? DataSize.ofKilobytes(64) : maxAnswerSize;
        maxStatementSize = maxStatementSize == null ? DataSize.ofMegabytes(10) : maxStatementSize;
        if (maxAnswerSize.toBytes() < 1 || maxStatementSize.toBytes() < 1) {
            throw new IllegalArgumentException("settle.switch.max-answer-size and max-statement-size must be at least 1 byte");
        }
    }

    /**
     * @param baseUrl where the bank is reached; left empty, the bank is not used
     * @param token the secret this bank and Settle share; empty means {@code settle.security.participant-token}
     */
    public record ParticipantConfig(String code, String name, String baseUrl, String token) {

        /** Without the secret, so that it does not reach a log. */
        @Override
        public String toString() {
            return code + " at " + baseUrl;
        }
    }
}
