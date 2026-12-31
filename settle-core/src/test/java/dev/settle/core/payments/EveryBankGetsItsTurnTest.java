package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Money;
import dev.settle.core.outbox.Outbox;
import dev.settle.core.outbox.OutboxEvent;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.MutableClock;
import dev.settle.core.support.StubParticipant;
import java.time.Duration;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** A bank that is down collects work that is overdue. That must not push out the work for the others. */
@IntegrationTest
@TestPropertySource(properties = {"settle.outbox.batch-size=2", "settle.resolution.batch-size=2"})
class EveryBankGetsItsTurnTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @Autowired PaymentService payments;
    @Autowired PaymentResolver resolver;
    @Autowired Outbox outbox;
    @Autowired TransactionRunner tx;
    @Autowired ParticipantRegistry participants;
    @Autowired LedgerFixtures fixtures;
    @Autowired MutableClock clock;

    StubParticipant down;
    StubParticipant other;
    List<UUID> overdue;
    UUID waiting;

    @BeforeEach
    void aBankWithMoreOverdueWorkThanABatchHolds() {
        clock.reset();
        down = StubParticipant.start().respondWith(503);
        other = StubParticipant.start().respondWith(503);
        participants.upsert(down.code(), "Down", down.baseUrl());
        participants.upsert(other.code(), "Other", other.baseUrl());
        Account alice = fixtures.customer(ZAR, 10_000);
        overdue = IntStream.range(0, 5).mapToObj(i -> failedOnce(alice, down)).toList();
        clock.advance(Duration.ofMillis(100)); // so that everything for the other bank comes later in the queue
        waiting = failedOnce(alice, other);
        clock.advance(Duration.ofSeconds(2));
    }

    @AfterEach
    void tearDown() {
        down.close();
        other.close();
        clock.reset();
    }

    @Test
    void aBatchOfDeliveriesHasRoomForEachBank() {
        List<UUID> claimed = tx.run(status -> outbox.claim(clock.instant())).stream().map(OutboxEvent::paymentId).toList();

        assertThat(claimed).contains(waiting);
        assertThat(claimed).filteredOn(overdue::contains).as("the oldest of the other bank").hasSize(2);
    }

    @Test
    void aSweepAsksEachBank() {
        resolver.sweep();

        assertThat(other.enquiries()).hasSize(1);
        assertThat(down.enquiries()).hasSize(2);
    }

    private UUID failedOnce(Account payer, StubParticipant bank) {
        UUID id = payments.submit(SubmitPayment.offUs(payer.id(), new Beneficiary(bank.code(), "B-1", null),
                Money.of(100, ZAR), null)).id();
        Await.until(() -> outbox.forPayment(id).orElseThrow().lastError() != null);
        return id;
    }
}
