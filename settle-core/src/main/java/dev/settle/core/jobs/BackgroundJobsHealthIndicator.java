package dev.settle.core.jobs;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.stereotype.Component;

/**
 * Says which background jobs have been running or failing for too long, at {@code /actuator/health/jobs}.
 *
 * <p>Settle is then DEGRADED rather than DOWN: it still takes payments. The overall health check
 * says so too, but with HTTP 200, because a host that restarts Settle on an error status would
 * otherwise do so whenever a job catches up after an outage.
 */
@Component
class BackgroundJobsHealthIndicator implements HealthIndicator {

    static final Status DEGRADED = new Status("DEGRADED", "a background job has been running or failing for too long");

    private final List<JobScheduler> jobs;
    private final Duration limit;

    BackgroundJobsHealthIndicator(List<JobScheduler> jobs, @Value("${settle.jobs.overrun-after:30s}") Duration limit) {
        this.jobs = jobs;
        this.limit = limit;
    }

    @Override
    public Health health() {
        Map<String, Long> overrunning = new TreeMap<>();
        Map<String, Long> failing = new TreeMap<>();
        for (JobScheduler job : jobs) {
            Duration runningFor = job.runningFor();
            if (runningFor.compareTo(limit) > 0) {
                overrunning.put(job.job(), runningFor.toSeconds());
            }
            Duration sinceSuccess = job.sinceSuccess();
            if (job.isFailing() && sinceSuccess.compareTo(limit) > 0) {
                failing.put(job.job(), sinceSuccess.toSeconds());
            }
        }
        return Health.status(overrunning.isEmpty() && failing.isEmpty() ? Status.UP : DEGRADED)
                .withDetail("overrunAfterSeconds", limit.toSeconds())
                .withDetail("overrunningForSeconds", overrunning)
                .withDetail("failingForSeconds", failing)
                .build();
    }
}
