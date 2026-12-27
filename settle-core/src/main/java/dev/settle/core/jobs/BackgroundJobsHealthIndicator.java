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
 * Says which background jobs have been running for too long, at {@code /actuator/health/jobs}.
 *
 * <p>It has a status of its own rather than DOWN, and the overall status ignores it. A host that
 * restarts Settle when that is DOWN would otherwise do so whenever a job catches up after an outage.
 */
@Component
class BackgroundJobsHealthIndicator implements HealthIndicator {

    static final Status OVERRUNNING = new Status("OVERRUNNING", "a background job has been running for too long");

    private final List<JobScheduler> jobs;
    private final Duration limit;

    BackgroundJobsHealthIndicator(List<JobScheduler> jobs, @Value("${settle.jobs.overrun-after:30s}") Duration limit) {
        this.jobs = jobs;
        this.limit = limit;
    }

    @Override
    public Health health() {
        Map<String, Long> overrunning = new TreeMap<>();
        for (JobScheduler job : jobs) {
            Duration runningFor = job.runningFor();
            if (runningFor.compareTo(limit) > 0) {
                overrunning.put(job.job(), runningFor.toSeconds());
            }
        }
        return Health.status(overrunning.isEmpty() ? Status.UP : OVERRUNNING)
                .withDetail("overrunAfterSeconds", limit.toSeconds())
                .withDetail("overrunningForSeconds", overrunning)
                .build();
    }
}
