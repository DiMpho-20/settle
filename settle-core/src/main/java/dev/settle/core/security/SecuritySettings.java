package dev.settle.core.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param enabled whether a login is required (false for local runs and tests)
 * @param operatorUsername the operator's user name
 * @param operatorPassword the operator's password, at least 12 characters
 * @param participantToken shared secret participant banks send with status reports; empty
 *     means callbacks are not checked
 */
@ConfigurationProperties("settle.security")
public record SecuritySettings(boolean enabled, String operatorUsername, String operatorPassword,
                               String participantToken) {

    static final int MIN_PASSWORD_LENGTH = 12;

    public SecuritySettings {
        operatorUsername = operatorUsername == null ? "" : operatorUsername.trim();
        operatorPassword = operatorPassword == null ? "" : operatorPassword;
        participantToken = participantToken == null ? "" : participantToken;
        if (enabled) {
            if (operatorUsername.isEmpty()) {
                throw new IllegalStateException("settle.security.operator-username must be set when security is enabled");
            }
            if (operatorPassword.length() < MIN_PASSWORD_LENGTH) {
                throw new IllegalStateException("settle.security.operator-password must be at least "
                        + MIN_PASSWORD_LENGTH + " characters when security is enabled");
            }
            if (participantToken.isEmpty()) {
                throw new IllegalStateException("settle.security.participant-token must be set when security is enabled,"
                        + " or anyone could send Settle a status report");
            }
        }
    }
}
