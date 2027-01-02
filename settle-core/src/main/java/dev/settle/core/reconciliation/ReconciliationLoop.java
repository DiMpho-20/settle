package dev.settle.core.reconciliation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reconciles settled cycles in the background. */
@Component
@ConditionalOnProperty(name = "settle.reconciliation.enabled", havingValue = "true", matchIfMissing = true)
class ReconciliationLoop {

    private final Reconciliation reconciliation;

    ReconciliationLoop(Reconciliation reconciliation) {
        this.reconciliation = reconciliation;
    }

    @Scheduled(scheduler = "reconciliationJob", fixedDelayString = "${settle.reconciliation.poll-interval:10s}")
    void run() {
        reconciliation.catchUp();
    }
}
