package dev.settle.core.settlement;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.faults.FaultPoints;
import dev.settle.core.incoming.IncomingInCycle;
import dev.settle.core.incoming.IncomingInCycle.Received;
import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.payments.InternalAccounts;
import dev.settle.core.payments.PaymentsInCycle;
import dev.settle.core.payments.PaymentsInCycle.Owed;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Settles a cycle after its cut-off: adds up what is owed to and by each bank, pays the difference with
 * one journal entry and moves the payments of both directions to SETTLED. All of that is one transaction, so a crash
 * leaves the cycle open and untouched, and settling a settled cycle again changes nothing.
 */
@Service
public class Settlement {

    private static final Logger log = LoggerFactory.getLogger(Settlement.class);
    static final String ENTRY_TYPE = "SETTLEMENT";

    private final SettlementCycles cycles;
    private final PaymentsInCycle payments;
    private final IncomingInCycle incoming;
    private final InternalAccounts accounts;
    private final Ledger ledger;
    private final ParticipantRegistry participants;
    private final TransactionRunner tx;
    private final FaultPoints faults;
    private final Clock clock;

    Settlement(SettlementCycles cycles, PaymentsInCycle payments, IncomingInCycle incoming, InternalAccounts accounts,
               Ledger ledger, ParticipantRegistry participants, TransactionRunner tx, FaultPoints faults, Clock clock) {
        this.cycles = cycles;
        this.payments = payments;
        this.incoming = incoming;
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
            List<SettlementPosition> positions = positions(cycleId);
            JournalEntryId entry = positions.isEmpty() ? null : pay(cycle, positions);
            cycles.markSettled(cycleId, entry, now);
            faults.reach(FaultPoints.Point.BEFORE_SETTLEMENT_COMMIT);
            log.info("Settlement cycle {} ({} {}) settled: {}", cycleId, cycle.currency(), cycle.businessDate(), positions);
            return cycles.find(cycleId).orElseThrow();
        }));
    }

    /** Per bank, in code order: what it has to receive or, if negative, to pay for the payments of the cycle so far. */
    public List<SettlementPosition> positions(long cycleId) {
        Map<String, SettlementPosition> positions = new TreeMap<>();
        for (Owed owed : payments.owed(cycleId)) {
            positions.put(owed.bankCode(), new SettlementPosition(owed.bankCode(), owed.payments(), 0, 0, owed.minorUnits()));
        }
        for (Received received : incoming.received(cycleId)) {
            var owed = positions.getOrDefault(received.bankCode(), new SettlementPosition(received.bankCode(), 0, 0, 0, 0));
            positions.put(received.bankCode(), new SettlementPosition(received.bankCode(), owed.payments(), received.payments(),
                    received.minorUnits(), Math.subtractExact(owed.netMinorUnits(), received.minorUnits())));
        }
        return List.copyOf(positions.values());
    }

    /**
     * Empties what is due to and due from every bank and moves only the difference through the account at
     * the central bank. That is nothing if both directions add up to the same.
     */
    private JournalEntryId pay(SettlementCycle cycle, List<SettlementPosition> banks) {
        Currency currency = cycle.currency();
        long net = 0;
        long received = 0;
        int count = 0;
        int incomingCount = 0;
        var entry = JournalEntryRequest.builder(ENTRY_TYPE, currency)
                .reference("settlement:" + cycle.id())
                .description("settlement of " + cycle.businessDate());
        for (SettlementPosition bank : banks) {
            if (bank.payments() > 0) {
                entry.debit(accounts.dueTo(bank.bankCode(), currency), Math.addExact(bank.netMinorUnits(), bank.incomingMinorUnits()));
            }
            if (bank.incoming() > 0) {
                entry.credit(accounts.dueFrom(bank.bankCode(), currency), bank.incomingMinorUnits());
            }
            net = Math.addExact(net, bank.netMinorUnits());
            received = Math.addExact(received, bank.incomingMinorUnits());
            count += bank.payments();
            incomingCount += bank.incoming();
            cycles.addPosition(cycle.id(), bank);
        }
        // The same payments from this side. What the banks sent is what Settle's customers received.
        cycles.addPosition(cycle.id(), new SettlementPosition(participants.ownBankCode(), count, incomingCount, received, -net));
        if (net > 0) {
            entry.credit(accounts.settlement(currency), net);
        } else if (net < 0) {
            entry.debit(accounts.settlement(currency), -net);
        }
        JournalEntryId id = ledger.post(entry.build());
        settledOrFail(cycle, "cleared", payments.markSettled(cycle.id()), count);
        settledOrFail(cycle, "incoming", incoming.markSettled(cycle.id()), incomingCount);
        return id;
    }

    private static void settledOrFail(SettlementCycle cycle, String kind, int moved, int expected) {
        if (moved != expected) {
            throw new IllegalStateException("cycle " + cycle.id() + " has " + expected + " " + kind + " payments, moved " + moved);
        }
    }
}
