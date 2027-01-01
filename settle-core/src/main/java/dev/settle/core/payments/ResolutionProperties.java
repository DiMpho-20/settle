package dev.settle.core.payments;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How long Settle waits for another bank before it starts asking, and how often it asks.
 *
 * @param enabled whether the background resolver runs
 * @param sweepInterval pause between two sweeps for payments that are due a check
 * @param instructionLifetime how long after creation an instruction may still be accepted
 * @param clockSkewMargin how far the banks' clocks may disagree; added to an instruction's expiry
 *     before "never received" is believed. At least the switch's request timeout
 * @param reportDeadline how long an accepted or acknowledged payment may go without news
 * @param firstEnquiryDelay wait after the first enquiry; doubles with each further one
 * @param maxEnquiryDelay upper limit for that wait
 * @param batchSize how many payments one sweep claims
 */
@ConfigurationProperties("settle.resolution")
public record ResolutionProperties(Boolean enabled, Duration sweepInterval, Duration instructionLifetime,
                                   Duration clockSkewMargin, Duration reportDeadline, Duration firstEnquiryDelay,
                                   Duration maxEnquiryDelay, Integer batchSize) {

    public ResolutionProperties {
        enabled = enabled == null || enabled;
        sweepInterval = orDefault(sweepInterval, Duration.ofSeconds(1));
        instructionLifetime = orDefault(instructionLifetime, Duration.ofSeconds(20));
        clockSkewMargin = clockSkewMargin == null ? Duration.ofSeconds(5) : clockSkewMargin;
        reportDeadline = orDefault(reportDeadline, Duration.ofSeconds(30));
        firstEnquiryDelay = orDefault(firstEnquiryDelay, Duration.ofSeconds(3));
        maxEnquiryDelay = orDefault(maxEnquiryDelay, Duration.ofMinutes(1));
        batchSize = batchSize == null ? 50 : batchSize;
        if (clockSkewMargin.isNegative() || batchSize < 1 || maxEnquiryDelay.compareTo(firstEnquiryDelay) < 0) {
            throw new IllegalArgumentException("invalid settle.resolution settings");
        }
    }

    /** How long the bank may accept a payment's instruction. {@code own} is what was asked for it, or null. */
    Duration lifetime(Duration own) {
        return own == null || own.compareTo(instructionLifetime) > 0 ? instructionLifetime : own;
    }

    /** When to ask about a payment without news. There is no use in waiting longer than its instruction lives. */
    Duration deadline(Duration own) {
        Duration settled = lifetime(own).plus(clockSkewMargin);
        return own == null || settled.compareTo(reportDeadline) > 0 ? reportDeadline : settled;
    }

    /** The wait after enquiry number {@code enquiry}, counted from 1. */
    Duration delayAfter(int enquiry) {
        Duration delay = firstEnquiryDelay;
        for (int i = 1; i < enquiry && delay.compareTo(maxEnquiryDelay) < 0; i++) {
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(maxEnquiryDelay) < 0 ? delay : maxEnquiryDelay;
    }

    private static Duration orDefault(Duration value, Duration fallback) {
        if (value == null) {
            return fallback;
        }
        if (!value.isPositive()) {
            throw new IllegalArgumentException("settle.resolution durations must be positive");
        }
        return value;
    }
}
