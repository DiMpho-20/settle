package dev.settle.core.payments;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Limits how many transactions work on money in transit at the same time. They all need the same
 * balance row, so more of them would not be faster, but if something holds that row they would each
 * hold a database connection while they wait, until none is left for payments that do not need it.
 * Enter before taking a connection, never inside a transaction. Work that also needs a customer's
 * balance row, which is every payment and every refund, enters {@link AccountGate} first. See ADR-0014.
 */
@Component
public class InTransitGate {

    /** As long as the connections' own lock timeout: whoever is inside is done or has given up by then. */
    private static final Duration WAIT = Duration.ofSeconds(2);

    private final Semaphore places;

    InTransitGate(@Value("${settle.payments.max-concurrent-in-transit:6}") int places) {
        if (places < 1) {
            throw new IllegalArgumentException("settle.payments.max-concurrent-in-transit must be at least 1");
        }
        this.places = new Semaphore(places, true);
    }

    public <T> T enter(Supplier<T> work) {
        try {
            if (!places.tryAcquire(WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new BusyException();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusyException();
        }
        try {
            return work.get();
        } finally {
            places.release();
        }
    }

    /** No place became free in time. Nothing was done, and the same request may be sent again. */
    public static final class BusyException extends RuntimeException {

        BusyException() {
            super("too many payments are waiting for the in-transit account");
        }
    }
}
