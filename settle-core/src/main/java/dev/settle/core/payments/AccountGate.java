package dev.settle.core.payments;

import dev.settle.core.ledger.AccountId;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Limits how many payments from or to one customer account are in progress at the same time. They
 * take turns at the account's balance row anyway, and without a limit one locked account would use
 * up the connections of all others. Enter before taking a connection, never inside a transaction,
 * and before {@link InTransitGate}. See ADR-0014.
 *
 * <p>Refunds have the same limit but are counted apart. A refund can wait for money in transit, and
 * the customer's own payments to other customers must not wait with it.
 */
@Component
public class AccountGate {

    private static final Duration WAIT = Duration.ofSeconds(2);

    /** Accounts share these by id. Two that meet here only wait for each other a little earlier. */
    private final Semaphore[] places;
    private final Semaphore[] refunds;

    AccountGate(@Value("${settle.payments.max-concurrent-per-account:3}") int perAccount) {
        if (perAccount < 1) {
            throw new IllegalArgumentException("settle.payments.max-concurrent-per-account must be at least 1");
        }
        places = semaphores(perAccount);
        refunds = semaphores(perAccount);
    }

    private static Semaphore[] semaphores(int permits) {
        return IntStream.range(0, 1024).mapToObj(i -> new Semaphore(permits, true)).toArray(Semaphore[]::new);
    }

    /** @param payee null if the money goes to another bank */
    public <T> T enter(AccountId payer, AccountId payee, Supplier<T> work) {
        // Always in ascending order, like the row locks, so that two payments cannot block each other.
        int[] needed = Stream.of(payer, payee == null ? payer : payee)
                .mapToInt(account -> Math.floorMod(account.value(), places.length)).distinct().sorted().toArray();
        return enter(places, needed, 0, work);
    }

    /** For work that gives {@code payer} money back. */
    public <T> T enterRefund(AccountId payer, Supplier<T> work) {
        return enter(refunds, new int[] {Math.floorMod(payer.value(), refunds.length)}, 0, work);
    }

    /** For synthetic money put on {@code account}. It takes turns with payments to the same account. */
    public <T> T enterDeposit(AccountId account, Supplier<T> work) {
        return enter(account, null, work);
    }

    private static <T> T enter(Semaphore[] places, int[] needed, int next, Supplier<T> work) {
        if (next == needed.length) {
            return work.get();
        }
        Semaphore place = places[needed[next]];
        try {
            if (!place.tryAcquire(WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new InTransitGate.BusyException();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InTransitGate.BusyException();
        }
        try {
            return enter(places, needed, next + 1, work);
        } finally {
            place.release();
        }
    }
}
