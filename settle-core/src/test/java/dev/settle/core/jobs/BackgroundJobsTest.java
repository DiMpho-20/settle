package dev.settle.core.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.Await;
import dev.settle.core.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

/** A job that hangs is visible, and stops nothing else. */
@IntegrationTest
@TestPropertySource(properties = "settle.jobs.overrun-after=200ms")
class BackgroundJobsTest {

    @LocalServerPort int port;
    @Autowired JobScheduler settlementJob;
    @Autowired JobScheduler outboxJob;
    @Autowired List<JobScheduler> jobs;
    @Autowired MeterRegistry registry;

    @Test
    void aJobThatHangsIsReportedUntilItEndsAndTheOthersGoOn() {
        assertThat(health("/jobs").getStatusCode().value()).isEqualTo(200);
        CountDownLatch stuck = new CountDownLatch(1);
        AtomicInteger others = new AtomicInteger();
        try {
            settlementJob.execute(() -> await(stuck));
            Await.until(() -> health("/jobs").getStatusCode().value() == 503);

            assertThat(health("/jobs").getBody().toString()).contains("DEGRADED", "overrunningForSeconds={settlement=");
            assertThat(health("").getStatusCode().value()).as("the host must not restart Settle for it").isEqualTo(200);
            assertThat(health("").getBody()).as("but it must not be told that all is well").containsEntry("status", "DEGRADED");
            assertThat(running("settlement")).isGreaterThanOrEqualTo(0.2);

            outboxJob.execute(others::incrementAndGet);
            Await.until(() -> others.get() == 1);
            assertThat(running("outbox")).isZero();
        } finally {
            stuck.countDown();
        }
        Await.until(() -> health("/jobs").getStatusCode().value() == 200);
        assertThat(health("").getBody()).containsEntry("status", "UP");
        assertThat(running("settlement")).isZero();
    }

    @Test
    void whicheverJobHangsAllTheOthersGoOn() {
        for (JobScheduler hanging : jobs) {
            CountDownLatch stuck = new CountDownLatch(1);
            try {
                hanging.execute(() -> await(stuck));
                for (JobScheduler other : jobs) {
                    if (other != hanging) {
                        AtomicInteger ran = new AtomicInteger();
                        other.execute(ran::incrementAndGet);
                        Await.until(() -> ran.get() == 1);
                    }
                }
                assertThat(hanging.runningFor()).as(hanging.job()).isPositive();
            } finally {
                stuck.countDown();
            }
        }
        assertThat(jobs).hasSize(5);
    }

    /** The runs are due much more often than they end, and none may start before the last one has ended. */
    @Test
    void aJobNeverRunsTwiceAtOnceHoweverLateItIs() {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        Runnable slow = () -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            sleep(50);
            running.decrementAndGet();
            runs.incrementAndGet();
        };
        var delayed = settlementJob.scheduleWithFixedDelay(slow, Duration.ofMillis(1));
        var atRate = settlementJob.scheduleAtFixedRate(slow, Duration.ofMillis(1)); // stricter than any job in use
        try {
            Await.until(() -> runs.get() >= 6);
        } finally {
            delayed.cancel(false);
            atRate.cancel(false);
        }
        assertThat(most.get()).isEqualTo(1);
        Await.until(() -> settlementJob.runningFor().isZero());
    }

    @Test
    void aRunThatFailsCountsAsEnded() {
        AtomicInteger later = new AtomicInteger();
        settlementJob.execute(() -> {
            throw new IllegalStateException("on purpose");
        });
        settlementJob.execute(later::incrementAndGet);

        Await.until(() -> later.get() == 1 && settlementJob.runningFor().isZero());
    }

    /** Each run ends at once, so nothing else would show that the work is never done. */
    @Test
    void aJobThatFailsEveryTimeIsReportedUntilARunSucceeds() {
        AtomicInteger failures = new AtomicInteger();
        var failing = settlementJob.scheduleWithFixedDelay(() -> {
            failures.incrementAndGet();
            throw new IllegalStateException("on purpose");
        }, Duration.ofMillis(20));
        try {
            Await.until(() -> health("/jobs").getStatusCode().value() == 503);
            assertThat(health("/jobs").getBody().toString()).contains("DEGRADED", "failingForSeconds={settlement=", "overrunningForSeconds={}");
            assertThat(failures.get()).as("it goes on trying").isGreaterThan(1);
            assertThat(sinceSuccess()).isGreaterThanOrEqualTo(0.2);
        } finally {
            failing.cancel(false);
        }
        settlementJob.execute(() -> {});
        Await.until(() -> health("/jobs").getStatusCode().value() == 200);
        assertThat(settlementJob.isFailing()).isFalse();
    }

    private double sinceSuccess() {
        return registry.get("settle.job.since.success").tag("job", "settlement").gauge().value();
    }

    private double running(String job) {
        return registry.get("settle.job.running").tag("job", job).gauge().value();
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> health(String group) {
        return RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {})
                .build().get().uri("/actuator/health" + group).retrieve().toEntity(Map.class);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
