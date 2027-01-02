package dev.settle.core.settlement;

import java.util.Currency;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Opens and settles cycles in the background. */
@Component
@ConditionalOnProperty(name = "settle.settlement.enabled", havingValue = "true", matchIfMissing = true)
class SettlementLoop {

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
        cycles.openCurrent(DEFAULT_CURRENCY);
        settlement.settleDue();
    }
}
