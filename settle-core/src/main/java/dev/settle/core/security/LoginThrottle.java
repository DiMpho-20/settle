package dev.settle.core.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Slows down guessing the operator's password. After {@value #FREE_ATTEMPTS} failures from one address,
 * further attempts from it are refused for a while without looking at the password: a second at first,
 * twice as long after each further failure, at most a minute.
 *
 * <p>An attempt takes a place before its password is looked at, and there are only as many places as
 * failures are still free. Without that, guesses sent at the same moment would all be looked at before
 * the first of them had failed. Attempts without a place wait for one, so that a script with the right
 * password can send several requests at once.
 *
 * <p>It goes by address and not by user name, so that guessing cannot keep the operator out from
 * elsewhere. It is kept in memory: a restart forgets it, and each instance counts for itself.
 */
class LoginThrottle {

    static final int FREE_ATTEMPTS = 5;
    static final int MAX_ADDRESSES = 10_000;
    /** More than this many requests from one address are refused instead of kept waiting. */
    static final int MAX_WAITING = 50;
    private static final int LONGEST_PAUSE_SECONDS = 60;
    private static final Duration FORGET_AFTER = Duration.ofMinutes(15);
    private static final Duration WAIT_FOR_A_PLACE = Duration.ofSeconds(5);

    private static final class Attempts {
        int failures;
        Instant lastFailure;
        int running;
        int waiting;

        /** How many passwords may be looked at together: as many as can still fail without a pause. */
        int places() {
            return Math.max(1, FREE_ATTEMPTS - failures);
        }
    }

    private final Clock clock;
    private final Map<String, Attempts> byAddress = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Attempts> eldest) {
            return size() > MAX_ADDRESSES;
        }
    };

    LoginThrottle(Clock clock) {
        this.clock = clock;
    }

    /**
     * Takes a place for an attempt from this address. Zero means that the password may be looked at,
     * and then {@link #ended} has to follow. Otherwise it is how long the address has to wait.
     */
    synchronized Duration begin(String address) {
        String network = network(address);
        long giveUp = System.nanoTime() + WAIT_FOR_A_PLACE.toNanos();
        while (true) {
            Duration pause = pauseFor(address);
            if (!pause.isZero()) {
                return pause;
            }
            Attempts attempts = byAddress.computeIfAbsent(network, n -> new Attempts());
            if (attempts.running < attempts.places()) {
                attempts.running++;
                return Duration.ZERO;
            }
            long millisLeft = (giveUp - System.nanoTime()) / 1_000_000;
            if (millisLeft <= 0 || attempts.waiting >= MAX_WAITING) {
                return Duration.ofSeconds(1);
            }
            attempts.waiting++;
            try {
                wait(millisLeft);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Duration.ofSeconds(1);
            } finally {
                attempts.waiting--;
            }
        }
    }

    /** Gives the place back. What came of the attempt has to be recorded first. */
    synchronized void ended(String address) {
        String network = network(address);
        Attempts attempts = byAddress.get(network);
        if (attempts == null) {
            return;
        }
        attempts.running = Math.max(0, attempts.running - 1);
        if (attempts.running == 0 && attempts.waiting == 0 && attempts.failures == 0) {
            byAddress.remove(network);
        }
        notifyAll();
    }

    /** How long this address has to wait before its next attempt is looked at. Zero if it need not. */
    synchronized Duration pauseFor(String address) {
        Attempts attempts = byAddress.get(network(address));
        if (attempts == null || attempts.failures < FREE_ATTEMPTS) {
            return Duration.ZERO;
        }
        int seconds = Math.min(LONGEST_PAUSE_SECONDS, 1 << Math.min(attempts.failures - FREE_ATTEMPTS, 10));
        Duration left = Duration.between(clock.instant(), attempts.lastFailure.plusSeconds(seconds));
        return left.isPositive() ? left : Duration.ZERO;
    }

    synchronized void failed(String address) {
        Instant now = clock.instant();
        Attempts attempts = byAddress.computeIfAbsent(network(address), n -> new Attempts());
        boolean forgotten = attempts.lastFailure != null && attempts.lastFailure.plus(FORGET_AFTER).isBefore(now);
        attempts.failures = forgotten ? 1 : attempts.failures + 1;
        attempts.lastFailure = now;
    }

    synchronized void succeeded(String address) {
        Attempts attempts = byAddress.get(network(address));
        if (attempts != null) {
            attempts.failures = 0;
        }
    }

    synchronized int size() {
        return byAddress.size();
    }

    /** An IPv4 address, or the first half of an IPv6 address, which is what one customer is given. */
    private static String network(String address) {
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
