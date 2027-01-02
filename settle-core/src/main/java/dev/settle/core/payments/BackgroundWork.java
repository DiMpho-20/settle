package dev.settle.core.payments;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the outbox relay and the resolver. Each can be switched off. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class BackgroundWork {

    @Component
    @ConditionalOnProperty(name = "settle.outbox.enabled", havingValue = "true", matchIfMissing = true)
    static class RelayLoop {

        private final InstructionRelay relay;

        RelayLoop(InstructionRelay relay) {
            this.relay = relay;
        }

        @Scheduled(scheduler = "outboxJob", fixedDelayString = "${settle.outbox.poll-interval:500ms}")
        void run() {
            relay.poll();
        }
    }

    @Component
    @ConditionalOnProperty(name = "settle.resolution.enabled", havingValue = "true", matchIfMissing = true)
    static class ResolverLoop {

        private final PaymentResolver resolver;

        ResolverLoop(PaymentResolver resolver) {
            this.resolver = resolver;
        }

        @Scheduled(scheduler = "resolutionJob", fixedDelayString = "${settle.resolution.sweep-interval:1s}")
        void run() {
            resolver.sweep();
        }
    }
}
