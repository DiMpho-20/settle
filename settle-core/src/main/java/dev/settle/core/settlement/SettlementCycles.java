package dev.settle.core.settlement;

import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.payments.ClearingCycles;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores cycles and decides which one a payment clears in.
 *
 * <p>Clearing takes a shared lock on its cycle and settling an exclusive one. So settling waits
 * for payments that are just clearing into the cycle, and none can slip in afterwards.
 */
@Repository
public class SettlementCycles implements ClearingCycles {

    private static final int MAX_ATTEMPTS = 5;

    private static final RowMapper<SettlementCycle> CYCLE = (rs, row) -> new SettlementCycle(
            rs.getLong("id"),
            Currency.getInstance(rs.getString("currency")),
            rs.getObject("business_date", java.time.LocalDate.class),
            rs.getTimestamp("opens_at").toInstant(),
            rs.getTimestamp("closes_at").toInstant(),
            SettlementCycle.Status.valueOf(rs.getString("status")),
            rs.getObject("journal_entry_id", Long.class),
            rs.getTimestamp("settled_at") == null ? null : rs.getTimestamp("settled_at").toInstant());

    private final JdbcClient jdbc;
    private final CutOffs cutOffs;
    private final Clock clock;

    SettlementCycles(JdbcClient jdbc, CutOffs cutOffs, Clock clock) {
        this.jdbc = jdbc;
        this.cutOffs = cutOffs;
        this.clock = clock;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Clearing clearNow(Currency currency) {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            // PostgreSQL keeps microseconds and would round up, which at a cut-off is the next cycle.
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            Optional<SettlementCycle> cycle = containing(currency, now, "FOR SHARE");
            if (cycle.isEmpty()) {
                open(currency, now);
            } else if (!cycle.get().settled()) {
                return new Clearing(cycle.get().id(), now);
            }
            // Otherwise the cycle settled while this waited for the lock: the time has moved on too.
        }
        throw new IllegalStateException("no open settlement cycle for the current time in " + currency
                + "; did the clock go back?");
    }

    /** Makes sure the current cycle exists, so that quiet days are settled and reconciled as well. */
    @Transactional
    public void openCurrent(Currency currency) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (containing(currency, now, "").isEmpty()) {
            open(currency, now);
        }
    }

    /**
     * Adds the cycle for {@code now}, unless another transaction just did. It opens where the last
     * one closed, however long ago that was, so that no moment falls between two cycles.
     */
    private void open(Currency currency, Instant now) {
        Instant opensAt = lastClose(currency).orElseGet(() -> cutOffs.atOrBefore(now));
        if (opensAt.isAfter(now)) {
            return; // Before the first cycle. The caller finds none and gives up.
        }
        Instant closesAt = cutOffs.after(now);
        jdbc.sql("""
                        INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at)
                        VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                        """)
                .params(currency.getCurrencyCode(), cutOffs.businessDate(closesAt), Timestamp.from(opensAt),
                        Timestamp.from(closesAt))
                .update();
    }

    private Optional<Instant> lastClose(Currency currency) {
        return jdbc.sql("SELECT closes_at FROM settlement_cycle WHERE currency = ? ORDER BY closes_at DESC LIMIT 1")
                .param(currency.getCurrencyCode())
                .query((rs, row) -> rs.getTimestamp(1).toInstant()).optional();
    }

    private Optional<SettlementCycle> containing(Currency currency, Instant time, String lock) {
        return jdbc.sql("SELECT * FROM settlement_cycle WHERE currency = :currency AND opens_at <= :time AND closes_at > :time "
                        + lock)
                .param("currency", currency.getCurrencyCode())
                .param("time", Timestamp.from(time))
                .query(CYCLE).optional();
    }

    /** Open cycles whose cut-off has passed, oldest first. */
    List<Long> due(Instant now) {
        return jdbc.sql("SELECT id FROM settlement_cycle WHERE status = 'OPEN' AND closes_at <= ? ORDER BY closes_at, id")
                .param(Timestamp.from(now.truncatedTo(ChronoUnit.MICROS))).query(Long.class).list();
    }

    /** Waits for every payment that is still clearing into the cycle, then keeps others out. */
    Optional<SettlementCycle> lock(long id) {
        return jdbc.sql("SELECT * FROM settlement_cycle WHERE id = ? FOR UPDATE").param(id).query(CYCLE).optional();
    }

    public Optional<SettlementCycle> find(long id) {
        return jdbc.sql("SELECT * FROM settlement_cycle WHERE id = ?").param(id).query(CYCLE).optional();
    }

    /** Newest first. */
    public List<SettlementCycle> latest(int limit) {
        return jdbc.sql("SELECT * FROM settlement_cycle ORDER BY closes_at DESC, id DESC LIMIT ?")
                .param(limit).query(CYCLE).list();
    }

    public List<SettlementPosition> positions(long cycleId) {
        return positions(List.of(cycleId)).getOrDefault(cycleId, List.of());
    }

    /** By cycle, in one query. A cycle without payments is left out. */
    public Map<Long, List<SettlementPosition>> positions(Collection<Long> cycleIds) {
        return jdbc.sql("SELECT * FROM settlement_position WHERE cycle_id = ANY(?) ORDER BY bank_code")
                .param(cycleIds.toArray(Long[]::new))
                .query((rs, row) -> Map.entry(rs.getLong("cycle_id"), new SettlementPosition(rs.getString("bank_code"), rs.getInt("payment_count"),
                        rs.getInt("incoming_count"), rs.getLong("incoming_amount"), rs.getLong("net_amount"))))
                .list().stream().collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    void addPosition(long cycleId, SettlementPosition position) {
        jdbc.sql("""
                        INSERT INTO settlement_position (cycle_id, bank_code, payment_count, incoming_count, incoming_amount, net_amount)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """)
                .params(cycleId, position.bankCode(), position.payments(), position.incoming(), position.incomingMinorUnits(),
                        position.netMinorUnits())
                .update();
    }

    void markSettled(long cycleId, JournalEntryId entry, Instant now) {
        jdbc.sql("UPDATE settlement_cycle SET status = 'SETTLED', journal_entry_id = ?, settled_at = ? WHERE id = ?")
                .params(entry == null ? null : entry.value(), Timestamp.from(now), cycleId)
                .update();
    }
}
