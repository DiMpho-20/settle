package dev.settle.core.settlement;

import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * When settlement cycles end.
 *
 * @param enabled whether due cycles are settled in the background
 * @param pollInterval pause between two looks for cycles that are due
 * @param cutOff local time at which a day's cycle closes; a payment cleared at exactly this time
 *     belongs to the next cycle
 * @param zone the time zone of the cut-off
 * @param cycleLength for demonstrations and tests: close a cycle every so often instead of daily
 */
@ConfigurationProperties("settle.settlement")
public record SettlementProperties(Boolean enabled, Duration pollInterval, LocalTime cutOff, ZoneId zone,
                                   Duration cycleLength) {

    public SettlementProperties {
        enabled = enabled == null || enabled;
        pollInterval = pollInterval == null ? Duration.ofSeconds(5) : pollInterval;
        cutOff = cutOff == null ? LocalTime.of(17, 0) : cutOff;
        zone = zone == null ? ZoneId.of("Africa/Johannesburg") : zone;
        if (cycleLength != null && cycleLength.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("settle.settlement.cycle-length must be at least 1s");
        }
    }
}
