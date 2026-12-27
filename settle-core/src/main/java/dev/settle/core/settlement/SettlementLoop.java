package dev.settle.core.settlement;

import java.util.Currency;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Opens and settles cycles in the background. */
@Component
@ConditionalOnProperty(name = "settle.settlement.enabled", havingValue = "true", matchIfMissing = true)
class SettlementLoop {

    private static final Logger log = LoggerFactory.getLogger(SettlementLoop.class);
    /** The only currency the simulated banks accept. Others get a cycle when a payment clears in them. */
    private static final Currency DEFAULT_CURRENCY = Currency.getInstance("ZAR");

    private final SettlementCycles cycles;
    private final Settlement settlement;

    SettlementLoop(SettlementCycles cycles, Settlement settlement) {
        this.cycles = cycles;
        this.settlement = settlement;
    }

    @Scheduled(scheduler = "settlementJob", fixedDelayString = "${settle.settlement.poll-interval:5s}")
    void run() {
        try {
            cycles.openCurrent(DEFAULT_CURRENCY);
            settlement.settleDue();
        } catch (RuntimeException e) {
            log.error("Settlement run failed; trying again at the next interval", e);
        }
    }
}
