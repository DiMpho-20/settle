package dev.settle.core.jobs;

import java.time.Duration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** The scheduler of one background job: one thread that no other job uses, and how long its run has taken. */
public final class JobScheduler extends ThreadPoolTaskScheduler {

    private final String job;
    private volatile Long startedAt;

    JobScheduler(String job) {
        this.job = job;
        setPoolSize(1);
        setThreadNamePrefix(job + "-");
    }

    String job() {
        return job;
    }

    /** How long the current run has taken so far; zero between runs. */
    Duration runningFor() {
        Long started = startedAt;
        return started == null ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - started);
    }

    @Override
    protected void beforeExecute(Thread thread, Runnable task) {
        super.beforeExecute(thread, task);
        startedAt = System.nanoTime();
    }

    @Override
    protected void afterExecute(Runnable task, Throwable failure) {
        startedAt = null;
        super.afterExecute(task, failure);
    }
}
