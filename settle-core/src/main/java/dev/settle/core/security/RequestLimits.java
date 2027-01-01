package dev.settle.core.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How much one address may ask of Settle. The defaults leave room for several open pages of the
 * console and for the demonstration scripts.
 *
 * @param enabled whether requests are counted. On as soon as a login is required, because that is how
 *     Settle runs where strangers can reach it
 * @param all every request
 * @param changes requests that change something, on top of {@code all}
 * @param checks requests that read whole tables, on top of {@code all}
 * @param atOnce how many requests of one address are worked on together. Further ones wait for a moment
 * @param checksAtOnce how many of the {@code checks} run together, for all addresses
 */
@ConfigurationProperties("settle.http.limits")
record RequestLimits(Boolean enabled,
                     @DefaultValue Rate all, @DefaultValue Rate changes, @DefaultValue Rate checks,
                     @DefaultValue("8") int atOnce, @DefaultValue("2") int checksAtOnce) {

    /**
     * @param burst how many requests may come at once after a pause
     * @param perMinute how many more are allowed each minute
     */
    record Rate(@DefaultValue("0") int burst, @DefaultValue("0") int perMinute) {

        private Rate or(int defaultBurst, int defaultPerMinute) {
            return burst == 0 && perMinute == 0 ? new Rate(defaultBurst, defaultPerMinute) : this;
        }
    }

    RequestLimits {
        all = all.or(300, 1200);
        changes = changes.or(60, 60);
        checks = checks.or(10, 20);
        for (Rate rate : new Rate[] {all, changes, checks}) {
            if (rate.burst() < 1 || rate.perMinute() < 1) {
                throw new IllegalArgumentException("settle.http.limits needs a burst and a rate per minute of at least 1");
            }
        }
        if (atOnce < 1 || checksAtOnce < 1) {
            throw new IllegalArgumentException("settle.http.limits needs room for at least one request at once");
        }
    }
}
