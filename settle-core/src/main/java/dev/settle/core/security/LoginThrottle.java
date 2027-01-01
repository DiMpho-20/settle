package dev.settle.core.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Slows down guessing a password. After {@value #FREE_ATTEMPTS} failures from one address,
 * further attempts from it are refused for a while without looking at the password: a second at first,
 * twice as long after each further failure, at most a minute.
 *
 * <p>It goes by address and not by user name, so that guessing cannot keep the operator or a
 * customer out from elsewhere. It is kept in memory: a restart forgets it, and each instance counts for itself.
 */
public class LoginThrottle {

    static final int FREE_ATTEMPTS = 5;
    static final int MAX_ADDRESSES = 10_000;
    private static final int LONGEST_PAUSE_SECONDS = 60;
    private static final Duration FORGET_AFTER = Duration.ofMinutes(15);

    private record Failures(int count, Instant last) {}

    private final Clock clock;
    private final Map<String, Failures> byAddress = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Failures> eldest) {
            return size() > MAX_ADDRESSES;
        }
    };

    LoginThrottle(Clock clock) {
        this.clock = clock;
    }

    /** How long this address has to wait before its next attempt is looked at. Zero if it need not. */
    public synchronized Duration pauseFor(String address) {
        Failures failures = byAddress.get(network(address));
        if (failures == null || failures.count() < FREE_ATTEMPTS) {
            return Duration.ZERO;
        }
        int seconds = Math.min(LONGEST_PAUSE_SECONDS, 1 << Math.min(failures.count() - FREE_ATTEMPTS, 10));
        Duration left = Duration.between(clock.instant(), failures.last().plusSeconds(seconds));
        return left.isPositive() ? left : Duration.ZERO;
    }

    public synchronized void failed(String address) {
        Instant now = clock.instant();
        byAddress.merge(network(address), new Failures(1, now), (before, one) ->
                before.last().plus(FORGET_AFTER).isBefore(now) ? one : new Failures(before.count() + 1, now));
    }

    synchronized void succeeded(String address) {
        byAddress.remove(network(address));
    }

    synchronized int size() {
        return byAddress.size();
    }

    /** An IPv4 address, or the first half of an IPv6 address, which is what one customer is given. */
    static String network(String address) {
        if (address == null) {
            return "";
        }
        if (!address.contains(":")) {
            return address;
        }
        try {
            byte[] bytes = java.net.InetAddress.ofLiteral(address).getAddress();
            return bytes.length == 4 ? address : java.util.HexFormat.of().formatHex(bytes, 0, 8);
        } catch (IllegalArgumentException e) {
            return address;
        }
    }
}
