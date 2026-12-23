package dev.settle.core.reconciliation;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param enabled whether statements are fetched and reconciled in the background
 * @param pollInterval pause between two rounds of asking banks for statements that are outstanding
 */
@ConfigurationProperties("settle.reconciliation")
public record ReconciliationProperties(Boolean enabled, Duration pollInterval) {

    public ReconciliationProperties {
        enabled = enabled == null || enabled;
        pollInterval = pollInterval == null ? Duration.ofSeconds(10) : pollInterval;
    }
}
