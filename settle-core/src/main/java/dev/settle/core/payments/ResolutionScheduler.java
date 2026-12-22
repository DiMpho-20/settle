package dev.settle.core.payments;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Runs the {@link PaymentResolver} in the background. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "settle.resolution.enabled", havingValue = "true", matchIfMissing = true)
class ResolutionScheduler {

    private static final Logger log = LoggerFactory.getLogger(ResolutionScheduler.class);

    private final PaymentResolver resolver;

    ResolutionScheduler(PaymentResolver resolver) {
        this.resolver = resolver;
    }

    @Scheduled(fixedDelayString = "${settle.resolution.sweep-interval:1s}")
    void sweep() {
        try {
            resolver.sweep();
        } catch (RuntimeException e) {
            log.error("Resolution sweep failed; trying again at the next interval", e);
        }
    }
}
