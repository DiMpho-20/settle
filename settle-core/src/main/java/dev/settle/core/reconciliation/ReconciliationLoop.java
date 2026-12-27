package dev.settle.core.reconciliation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reconciles settled cycles in the background. */
@Component
@ConditionalOnProperty(name = "settle.reconciliation.enabled", havingValue = "true", matchIfMissing = true)
class ReconciliationLoop {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationLoop.class);

    private final Reconciliation reconciliation;

    ReconciliationLoop(Reconciliation reconciliation) {
        this.reconciliation = reconciliation;
    }

    @Scheduled(scheduler = "reconciliationJob", fixedDelayString = "${settle.reconciliation.poll-interval:10s}")
    void run() {
        try {
            // One statement per bank and round; go on at once while there is a backlog.
            int reconciled;
            do {
                reconciled = reconciliation.poll();
            } while (reconciled > 0);
        } catch (RuntimeException e) {
            log.error("Reconciliation run failed; trying again at the next interval", e);
        }
    }
}
