package dev.settle.core.centralbank;

import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A central bank in tables of its own. Every request is a transaction of its own, so what it has booked
 * stays booked when Settle stops before it hears of it, as with a real one.
 *
 * <p>It can be made to fail for a number of requests. That is kept in the database, so it does not matter
 * which instance of Settle asks.
 */
@Component
public class SimulatedCentralBank implements CentralBank {

    private static final Logger log = LoggerFactory.getLogger(SimulatedCentralBank.class);

    public enum Scenario {
        NORMAL,
        /** It moves the money, and its answer is lost. */
        LOSE_ANSWER,
        /** It does not hear the request. */
        STAY_SILENT,
        /** A bank that has to pay does not have the money. */
        REFUSE
    }

    /** @param requests for how many more requests; 0 if it behaves as usual */
    public record Behaviour(Scenario scenario, int requests) {}

    /** @param moved what its settlements have added to the bank's account so far, in minor units */
    public record Holding(String bankCode, Currency currency, long moved, long settlements) {}

    private record Outcome(Answer answer, String silence) {}

    private final JdbcClient jdbc;
    private final TransactionTemplate own;

    SimulatedCentralBank(JdbcClient jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.own = new TransactionTemplate(transactions);
        own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public Answer settle(Request request) {
        Outcome outcome = own.execute(status -> decide(request));
        if (outcome.silence() != null) {
            throw new NoAnswerException(outcome.silence());
        }
        return outcome.answer();
    }

    private Outcome decide(Request request) {
        Scenario scenario = nextScenario();
        if (scenario == Scenario.STAY_SILENT) {
            return new Outcome(null, "it did not answer");
        }
        // Two requests with one reference at the same time: the second waits here and then finds it booked.
        boolean first = jdbc.sql("INSERT INTO central_bank_settlement (reference, currency) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .params(request.reference(), request.currency().getCurrencyCode()).update() == 1;
        if (!first) {
            Map<String, Long> booked = positions(request.reference());
            if (!booked.equals(request.positions())) {
                throw new IllegalStateException(request.reference() + " was settled with " + booked + " and cannot be settled with " + request.positions());
            }
        } else if (scenario == Scenario.REFUSE) {
            jdbc.sql("DELETE FROM central_bank_settlement WHERE reference = ?").param(request.reference()).update();
            String poorest = request.positions().entrySet().stream().min(Map.Entry.comparingByValue()).orElseThrow().getKey();
            return new Outcome(new Answer(false, poorest + " does not have enough money at the central bank"), null);
        } else {
            request.positions().forEach((bank, net) -> jdbc.sql("INSERT INTO central_bank_position (reference, bank_code, net_amount) VALUES (?, ?, ?)")
                    .params(request.reference(), bank, net).update());
        }
        log.info("Simulated central bank {} {}", first ? "settled" : "had already settled", request.reference());
        return new Outcome(new Answer(true, null), scenario == Scenario.LOSE_ANSWER ? "its answer was lost" : null);
    }

    private Map<String, Long> positions(String reference) {
        Map<String, Long> positions = new TreeMap<>();
        jdbc.sql("SELECT bank_code, net_amount FROM central_bank_position WHERE reference = ?").param(reference)
                .query(rs -> { positions.put(rs.getString(1), rs.getLong(2)); });
        return positions;
    }

    private Scenario nextScenario() {
        return jdbc.sql("UPDATE central_bank_behaviour SET requests = requests - 1 WHERE requests > 0 RETURNING scenario")
                .query(String.class).optional().map(Scenario::valueOf).orElse(Scenario.NORMAL);
    }

    /** Makes the next requests fail in this way. */
    public void behave(Scenario scenario, int requests) {
        jdbc.sql("UPDATE central_bank_behaviour SET scenario = ?, requests = ?")
                .params(scenario.name(), scenario == Scenario.NORMAL ? 0 : requests).update();
    }

    public Behaviour behaviour() {
        return jdbc.sql("SELECT scenario, requests FROM central_bank_behaviour")
                .query((rs, row) -> rs.getInt(2) == 0 ? new Behaviour(Scenario.NORMAL, 0) : new Behaviour(Scenario.valueOf(rs.getString(1)), rs.getInt(2))).single();
    }

    /** What its own books say about each bank. */
    public List<Holding> holdings() {
        return jdbc.sql("""
                        SELECT p.bank_code, s.currency, sum(p.net_amount) AS moved, count(*) AS settlements
                          FROM central_bank_position p JOIN central_bank_settlement s USING (reference)
                         GROUP BY p.bank_code, s.currency ORDER BY s.currency, p.bank_code
                        """)
                .query((rs, row) -> new Holding(rs.getString(1), Currency.getInstance(rs.getString(2)), rs.getLong(3), rs.getLong(4))).list();
    }
}
