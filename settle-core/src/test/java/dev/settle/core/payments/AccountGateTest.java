package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.ledger.AccountId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AccountGateTest {

    static final AccountId ALICE = new AccountId(1);
    static final AccountId BOB = new AccountId(2);
    static final AccountId CAROL = new AccountId(3);

    @Test
    void aFullAccountTurnsAwayItsOwnPaymentsOnly() throws Exception {
        AccountGate gate = new AccountGate(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> first = clients.submit(() -> gate.enter(ALICE, null, () -> {
                entered.countDown();
                await(finish);
                return "paid";
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> gate.enter(BOB, ALICE, () -> "paid")).isInstanceOf(InTransitGate.BusyException.class);
            assertThat(gate.enter(BOB, CAROL, () -> "paid")).isEqualTo("paid"); // Bob's own place was given back
            finish.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("paid");
        }
        assertThat(gate.enter(ALICE, BOB, () -> "paid")).isEqualTo("paid");
    }

    @Test
    void aFailedPaymentGivesItsPlacesBack() {
        AccountGate gate = new AccountGate(1);
        assertThatThrownBy(() -> gate.enter(ALICE, BOB, () -> { throw new IllegalStateException("no"); }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(gate.enter(ALICE, BOB, () -> "paid")).isEqualTo("paid");
    }

    @Test
    void paymentsInOppositeDirectionsDoNotBlockEachOther() throws Exception {
        AccountGate gate = new AccountGate(1);
        List<Future<Integer>> payments = new ArrayList<>();
        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 500; i++) {
                boolean forth = i % 2 == 0;
                payments.add(clients.submit(() -> gate.enter(forth ? ALICE : BOB, forth ? BOB : ALICE, () -> 1)));
            }
            for (Future<Integer> payment : payments) {
                assertThat(payment.get(10, TimeUnit.SECONDS)).isEqualTo(1);
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
