package dev.settle.core.jobs;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.List;
import org.springframework.stereotype.Component;

/** How long each job's current run has taken, and how long ago one succeeded. A job that hangs or keeps failing shows as a line that only climbs. */
@Component
class JobMetrics implements MeterBinder {

    private final List<JobScheduler> jobs;

    JobMetrics(List<JobScheduler> jobs) {
        this.jobs = jobs;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        for (JobScheduler job : jobs) {
            Gauge.builder("settle.job.running", job, j -> j.runningFor().toMillis() / 1000.0).baseUnit("seconds")
                    .description("How long the job's current run has taken; 0 between runs").tag("job", job.job())
                    .register(registry);
            Gauge.builder("settle.job.since.success", job, j -> j.sinceSuccess().toMillis() / 1000.0).baseUnit("seconds")
                    .description("How long ago a run of the job last ended without an error").tag("job", job.job())
                    .register(registry);
        }
    }
}
