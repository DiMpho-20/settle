package dev.settle.simulator;

import dev.settle.messages.PaymentStatusReport;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Delivers status reports to Settle asynchronously, retrying a few times if Settle is unreachable. */
@Component
public class StatusReportSender implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(StatusReportSender.class);
    static final int MAX_ATTEMPTS = 5;

    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
    private final RestClient http = RestClient.create();
    private final SimulatorSettings settings;
    private final SimulatedBank bank;

    public StatusReportSender(SimulatorSettings settings, SimulatedBank bank) {
        this.settings = settings;
        this.bank = bank;
    }

    public void sendLater(PaymentStatusReport report, Duration delay) {
        schedule(report, delay, 1);
    }

    void runLater(Runnable task, Duration delay) {
        scheduler.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Pending work dies with the bank, as it would in a crash. */
    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }

    private void schedule(PaymentStatusReport report, Duration delay, int attempt) {
        scheduler.schedule(() -> deliver(report, attempt), delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void deliver(PaymentStatusReport report, int attempt) {
        String url = settings.settleUrl() + "/participants/" + bank.bankCode() + "/status-reports";
        try {
            http.post().uri(url).contentType(MediaType.APPLICATION_JSON).body(report).retrieve().toBodilessEntity();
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
