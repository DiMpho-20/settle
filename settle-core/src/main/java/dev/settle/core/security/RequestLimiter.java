package dev.settle.core.security;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Counts requests by address. Each address has a store of requests that fills up again with time, and
 * a number of places for requests that are worked on together, so that one visitor can neither keep
 * Settle busy nor hold all of its database connections.
 *
 * <p>It is kept in memory, and each instance counts for itself. An attacker with many addresses is
 * not stopped by it; the number of guests and the gates in front of the database are for everyone.
 */
class RequestLimiter {

    enum Kind { READ, CHANGE, CHECK }

    static final int MAX_ADDRESSES = 10_000;
    private static final Duration WAIT = Duration.ofSeconds(5);

    /** What a request got: it may go on, and has to be closed afterwards, or it has to wait. */
    record Admission(Duration retryAfter, Runnable end) implements AutoCloseable {

        boolean granted() {
            return retryAfter.isZero();
        }

        @Override
        public void close() {
            end.run();
        }
    }

    private static final class Store {
        private final RequestLimits.Rate rate;
        private double left;
        private long countedAt;

        Store(RequestLimits.Rate rate, long now) {
            this.rate = rate;
            this.left = rate.burst();
            this.countedAt = now;
        }

        /** How long until there is one again, and zero if there is one now. */
        Duration until(long now) {
            left = Math.min(rate.burst(), left + (now - countedAt) * (rate.perMinute() / 60e9));
            countedAt = now;
            return left >= 1 ? Duration.ZERO : Duration.ofNanos((long) Math.ceil((1 - left) * 60e9 / rate.perMinute()));
        }
    }

    private final class Client {
        final Store all;
        final Store changes;
        final Store checks;
        final Semaphore places = new Semaphore(limits.atOnce(), true);

        Client(long now) {
            all = new Store(limits.all(), now);
            changes = new Store(limits.changes(), now);
            checks = new Store(limits.checks(), now);
        }
    }

    private final RequestLimits limits;
    private final LongSupplier nanos;
    private final Semaphore checks;
    private final Map<String, Client> clients = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Client> eldest) {
            return super.size() > MAX_ADDRESSES;
        }
    };

    RequestLimiter(RequestLimits limits, LongSupplier nanos) {
        this.limits = limits;
        this.nanos = nanos;
        this.checks = new Semaphore(limits.checksAtOnce(), true);
    }

    Admission admit(String address, Kind kind) {
        Client client;
        synchronized (this) {
            long now = nanos.getAsLong();
            client = clients.computeIfAbsent(ClientNetwork.of(address), network -> new Client(now));
            Store own = switch (kind) {
                case READ -> null;
                case CHANGE -> client.changes;
                case CHECK -> client.checks;
            };
            Duration wait = client.all.until(now);
            if (own != null && own.until(now).compareTo(wait) > 0) {
                wait = own.until(now);
            }
            if (!wait.isZero()) {
                return refused(wait);
            }
            client.all.left--;
            if (own != null) {
                own.left--;
            }
        }
        if (!take(client.places)) {
            return refused(Duration.ofSeconds(1));
        }
        if (kind != Kind.CHECK) {
            return new Admission(Duration.ZERO, client.places::release);
        }
        if (!take(checks)) {
            client.places.release();
            return refused(Duration.ofSeconds(1));
        }
        return new Admission(Duration.ZERO, () -> {
            checks.release();
            client.places.release();
        });
    }

    synchronized int size() {
        return clients.size();
    }

    private static Admission refused(Duration retryAfter) {
        return new Admission(retryAfter, () -> {});
    }

    private static boolean take(Semaphore places) {
        try {
            return places.tryAcquire(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
