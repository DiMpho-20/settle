package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.ledger.AccountId;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Both gates under load: never more inside than they allow, and every place given back. */
@Timeout(30)
class InTransitGateTest {

    static final int CLIENTS = 60;
    static final AccountId ALICE = new AccountId(1);

    interface Gate {
        void enter(Supplier<Integer> work);
    }

    @Test
    void neverMoreThanTheLimitAreInsideAndAllGetIn() throws Exception {
        assertLimit(new InTransitGate(6)::enter, 6);
        AccountGate accounts = new AccountGate(3);
        assertLimit(work -> accounts.enter(ALICE, null, work), 3);
        assertLimit(work -> accounts.enterRefund(ALICE, work), 3);
    }

    /** Refunds that wait for money in transit must not hold up what the customer pays to others. */
    @Test
    void refundsDoNotTakeThePlacesOfPayments() throws Exception {
        AccountGate accounts = new AccountGate(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            clients.submit(() -> accounts.enterRefund(ALICE, () -> {
                entered.countDown();
                return await(finish);
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(accounts.enter(ALICE, null, () -> "paid")).isEqualTo("paid");
            assertThatThrownBy(() -> accounts.enterRefund(ALICE, () -> "refunded")).isInstanceOf(InTransitGate.BusyException.class);
            finish.countDown();
        }
    }

    @Test
    void placesComeBackAfterFailuresAndAfterWaitersThatWereInterrupted() throws Exception {
        InTransitGate gate = new InTransitGate(2);
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> gate.enter(() -> { throw new IllegalStateException("no"); })).hasMessage("no");
            assertThatThrownBy(() -> gate.enter(() -> { throw new StackOverflowError(); })).isInstanceOf(StackOverflowError.class);
        }
        CountDownLatch full = new CountDownLatch(2);
        CountDownLatch finish = new CountDownLatch(1);
        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 2; i++) {
                clients.submit(() -> gate.enter(() -> {
                    full.countDown();
                    return await(finish);
                }));
            }
            assertThat(full.await(5, TimeUnit.SECONDS)).isTrue();

            AtomicInteger turnedAway = new AtomicInteger();
            List<Thread> waiters = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                waiters.add(Thread.startVirtualThread(() -> {
                    try {
                        gate.enter(() -> 1);
                    } catch (InTransitGate.BusyException e) {
                        turnedAway.addAndGet(Thread.currentThread().isInterrupted() ? 1 : 0);
                    }
                }));
            }
            for (Thread waiter : waiters) {
                waiter.interrupt();
                assertThat(waiter.join(Duration.ofSeconds(1))).isTrue();
            }
            assertThat(turnedAway.get()).as("told so, and still interrupted").isEqualTo(5);
            finish.countDown();
        }
        assertLimit(gate::enter, 2);
    }

    /** Runs many at once and checks that the limit is reached, which shows that no place is lost, and never passed. */
    private static void assertLimit(Gate gate, int limit) throws Exception {
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CountDownLatch full = new CountDownLatch(limit);
        List<Future<?>> done = new ArrayList<>();
        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < CLIENTS; i++) {
                done.add(clients.submit(() -> gate.enter(() -> {
                    most.accumulateAndGet(inside.incrementAndGet(), Math::max);
                    full.countDown();
                    await(full); // the first ones stay until the gate is full
                    return inside.decrementAndGet();
                })));
            }
            for (Future<?> client : done) {
                client.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(most.get()).isEqualTo(limit);
        assertThat(inside.get()).isZero();
    }

    private static int await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            return 1;
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
