package dev.settle.core.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param enabled whether the background relay polls
 * @param pollInterval pause between two polls; new events are also sent right after commit
 * @param batchSize how many events one poll claims for each bank
 * @param claimLease how long a claimed event is left alone before another relay may take it; must
 *     be longer than one send takes
 * @param firstRetryDelay wait after the first failed attempt; doubles with each further one
 * @param maxRetryDelay upper limit for that wait
 * @param maxAttempts attempts before an event becomes a dead letter
 */
@ConfigurationProperties("settle.outbox")
public record OutboxProperties(Boolean enabled, Duration pollInterval, Integer batchSize, Duration claimLease,
                               Duration firstRetryDelay, Duration maxRetryDelay, Integer maxAttempts) {

    public OutboxProperties {
        enabled = enabled == null || enabled;
        pollInterval = pollInterval == null ? Duration.ofMillis(500) : pollInterval;
        batchSize = batchSize == null ? 50 : batchSize;
        claimLease = claimLease == null ? Duration.ofSeconds(5) : claimLease;
        firstRetryDelay = firstRetryDelay == null ? Duration.ofSeconds(1) : firstRetryDelay;
        maxRetryDelay = maxRetryDelay == null ? Duration.ofSeconds(5) : maxRetryDelay;
        maxAttempts = maxAttempts == null ? 10 : maxAttempts;
        if (!pollInterval.isPositive() || batchSize < 1 || !claimLease.isPositive() || !firstRetryDelay.isPositive()
                || maxRetryDelay.compareTo(firstRetryDelay) < 0 || maxAttempts < 1) {
            throw new IllegalArgumentException("invalid settle.outbox settings");
        }
    }

    /** The wait after failed attempt number {@code attempt}, counted from 1. */
    public Duration delayAfter(int attempt) {
        Duration delay = firstRetryDelay;
        for (int i = 1; i < attempt && delay.compareTo(maxRetryDelay) < 0; i++) {
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(maxRetryDelay) < 0 ? delay : maxRetryDelay;
    }
}
