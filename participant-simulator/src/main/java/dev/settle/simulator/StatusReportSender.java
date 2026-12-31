package dev.settle.simulator;

import dev.settle.messages.CorrelationId;
import dev.settle.messages.PaymentStatusReport;
import io.micrometer.context.ContextSnapshotFactory;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Delivers status reports to Settle asynchronously, retrying a few times if Settle is unreachable. */
@Component
public class StatusReportSender implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(StatusReportSender.class);
    static final int MAX_ATTEMPTS = 5;
    static final String PARTICIPANT_TOKEN_HEADER = "Settle-Participant-Token";

    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
    /** Waiting for Settle blocks a thread, and one slow answer must not hold up the bank's other work. */
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final RestClient http;
    private final ContextSnapshotFactory context = ContextSnapshotFactory.builder().build();
    private final SimulatorSettings settings;
    private final SimulatedBank bank;

    private final String settleToken;

    public StatusReportSender(SimulatorSettings settings, SimulatedBank bank,
                              @Value("${sim.settle-token:}") String settleToken, RestClient.Builder http) {
        this.settings = settings;
        this.bank = bank;
        this.settleToken = settleToken;
        this.http = http.build();
    }

    public void sendLater(PaymentStatusReport report, Duration delay) {
        schedule(report, delay, 1);
    }

    void runLater(Runnable task, Duration delay) {
        // The task still belongs to the request that caused it: same trace, same correlation id.
        Runnable work = context.captureAll().wrap(task);
        scheduler.schedule(() -> workers.execute(work), delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Pending work dies with the bank, as it would in a crash. */
    @Override
    public void destroy() {
        scheduler.shutdownNow();
        workers.shutdownNow();
    }

    private void schedule(PaymentStatusReport report, Duration delay, int attempt) {
        runLater(() -> deliver(report, attempt), delay);
    }

    private void deliver(PaymentStatusReport report, int attempt) {
        String url = settings.settleUrl() + "/participants/" + bank.bankCode() + "/status-reports";
        try {
            http.post().uri(url).contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> {
                        String correlationId = MDC.get(CorrelationId.LOG_KEY);
                        if (correlationId != null) {
                            headers.set(CorrelationId.HEADER, correlationId);
                        }
                        // Settle's shared secret for this bank, when the deployment sets one.
                        if (!settleToken.isBlank()) {
                            headers.set(PARTICIPANT_TOKEN_HEADER, settleToken);
                        }
                    })
                    .body(report).retrieve().toBodilessEntity();
            log.info("Delivered {} for {} ({})", report.transactionStatus(), report.originalEndToEndId(), report.messageId());
        } catch (RuntimeException e) {
            if (attempt >= MAX_ATTEMPTS) {
                log.error("Giving up on status report {} after {} attempts", report.messageId(), attempt, e);
                return;
            }
            log.warn("Status report {} attempt {} failed: {}", report.messageId(), attempt, e.getMessage());
            schedule(report, Duration.ofMillis(200L << attempt), attempt + 1);
        }
    }
}
