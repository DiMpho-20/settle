package dev.settle.core.settlement;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.faults.FaultPoints;
import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.payments.InternalAccounts;
import dev.settle.core.payments.PaymentsInCycle;
import dev.settle.core.payments.PaymentsInCycle.Owed;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Settles a cycle after its cut-off: adds up what is owed to each bank, pays all of it with one
 * journal entry and moves the payments to SETTLED. All of that is one transaction, so a crash
 * leaves the cycle open and untouched, and settling a settled cycle again changes nothing.
 */
@Service
public class Settlement {

    private static final Logger log = LoggerFactory.getLogger(Settlement.class);
    static final String ENTRY_TYPE = "SETTLEMENT";

    private final SettlementCycles cycles;
    private final PaymentsInCycle payments;
    private final InternalAccounts accounts;
    private final Ledger ledger;
    private final ParticipantRegistry participants;
    private final TransactionRunner tx;
    private final FaultPoints faults;
    private final Clock clock;

    Settlement(SettlementCycles cycles, PaymentsInCycle payments, InternalAccounts accounts, Ledger ledger,
               ParticipantRegistry participants, TransactionRunner tx, FaultPoints faults, Clock clock) {
        this.cycles = cycles;
        this.payments = payments;
        this.accounts = accounts;
        this.ledger = ledger;
        this.participants = participants;
        this.tx = tx;
        this.faults = faults;
        this.clock = clock;
    }

    /** Settles every cycle whose cut-off has passed, oldest first. Returns how many it looked at. */
    public int settleDue() {
        List<Long> due = cycles.due(clock.instant());
        for (long id : due) {
            try {
                settle(id);
            } catch (RuntimeException e) {
                log.error("Settlement cycle {} failed and stays open; trying again at the next interval", id, e);
            }
        }
        return due.size();
    }

    /** Settles one cycle, or returns it unchanged if that has happened. Empty if there is no such cycle. */
    public Optional<SettlementCycle> settle(long cycleId) {
        return tx.run(status -> cycles.lock(cycleId).map(cycle -> {
            if (cycle.settled()) {
                return cycle;
            }
            Instant now = clock.instant();
            if (now.isBefore(cycle.closesAt())) {
                throw new IllegalStateException("settlement cycle " + cycleId + " is open until " + cycle.closesAt());
            }
            List<Owed> owed = payments.owed(cycleId);
            JournalEntryId entry = owed.isEmpty() ? null : pay(cycle, owed);
            cycles.markSettled(cycleId, entry, now);
            faults.reach(FaultPoints.Point.BEFORE_SETTLEMENT_COMMIT);
            log.info("Settlement cycle {} ({} {}) settled: {}", cycleId, cycle.currency(), cycle.businessDate(), owed);
            return cycles.find(cycleId).orElseThrow();
        }));
    }

    private JournalEntryId pay(SettlementCycle cycle, List<Owed> owed) {
        long total = 0;
        int count = 0;
        var entry = JournalEntryRequest.builder(ENTRY_TYPE, cycle.currency())
                .reference("settlement:" + cycle.id())
                .description("settlement of " + cycle.businessDate());
        for (Owed bank : owed) {
            total = Math.addExact(total, bank.minorUnits());
            count += bank.payments();
            entry.debit(accounts.dueTo(bank.bankCode(), cycle.currency()), bank.minorUnits());
            cycles.addPosition(cycle.id(), new SettlementPosition(bank.bankCode(), bank.payments(), bank.minorUnits()));
        }
        cycles.addPosition(cycle.id(), new SettlementPosition(participants.ownBankCode(), count, -total));
        JournalEntryId id = ledger.post(entry.credit(accounts.settlement(cycle.currency()), total).build());
        int moved = payments.markSettled(cycle.id());
        if (moved != count) {
            throw new IllegalStateException("cycle " + cycle.id() + " has " + count + " cleared payments, moved " + moved);
        }
        return id;
    }
}
