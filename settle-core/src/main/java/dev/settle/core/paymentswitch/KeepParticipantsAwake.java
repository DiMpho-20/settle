package dev.settle.core.paymentswitch;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * On a free hosting tier a service goes to sleep after a quiet spell, and the next request waits
 * about a minute for it to wake. While Settle itself is awake, this pings every participant on a
 * fixed interval (and once at start-up), so the simulated bank is awake whenever Settle is.
 * Off unless {@code settle.switch.keep-awake-interval} is set.
 */
@Component
class KeepParticipantsAwake implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(KeepParticipantsAwake.class);

    private final ParticipantRegistry participants;
    private final ParticipantClient client;
    private final Duration interval;
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    KeepParticipantsAwake(ParticipantRegistry participants, ParticipantClient client,
                          @Value("${settle.switch.keep-awake-interval:}") Duration interval) {
        this.participants = participants;
        this.client = client;
        this.interval = interval;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (interval == null || interval.isZero() || interval.isNegative()) {
            return;
        }
        log.info("Pinging participants every {} to keep them awake", interval);
        scheduler.scheduleWithFixedDelay(this::pingAll, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    void pingAll() {
        for (Participant participant : participants.all()) {
            try {
                if (!client.ping(participant)) {
                    log.info("Participant {} did not answer the keep-awake ping (it may be waking up)", participant.code());
                }
            } catch (RuntimeException e) {
                log.warn("Keep-awake ping to {} failed", participant.code(), e);
            }
        }
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }
}
