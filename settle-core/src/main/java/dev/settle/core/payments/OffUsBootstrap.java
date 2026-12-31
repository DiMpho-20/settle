package dev.settle.core.payments;

import dev.settle.core.paymentswitch.Participant;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import java.util.Currency;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Syncs participants from configuration and makes sure their internal accounts exist. Idempotent. */
@Component
class OffUsBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(OffUsBootstrap.class);
    static final Currency DEFAULT_CURRENCY = Currency.getInstance("ZAR");

    private final ParticipantRegistry registry;
    private final InternalAccounts accounts;

    OffUsBootstrap(ParticipantRegistry registry, InternalAccounts accounts) {
        this.registry = registry;
        this.accounts = accounts;
    }

    @Override
    public void run(ApplicationArguments args) {
        accounts.inTransit(DEFAULT_CURRENCY);
        for (Participant participant : registry.syncFromConfiguration()) {
            accounts.dueTo(participant.code(), DEFAULT_CURRENCY);
            accounts.dueFrom(participant.code(), DEFAULT_CURRENCY);
            log.info("Participant {} ({}) routed to {}", participant.code(), participant.name(), participant.baseUrl());
        }
    }
}
