package dev.settle.core.jobs;

import java.time.Duration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.TaskUtils;

/**
 * The scheduler of one background job: one thread that no other job uses, how long its run has taken, and
 * when a run last succeeded. A run that fails is logged, and the next one starts at its usual time.
 */
public final class JobScheduler extends ThreadPoolTaskScheduler {

    private final String job;
    private volatile Long startedAt;
    private volatile Long succeededAt; // or when the first run began
    private volatile boolean failed;
    private boolean runFailed; // only the one thread uses it

    JobScheduler(String job) {
        this.job = job;
        setPoolSize(1);
        setThreadNamePrefix(job + "-");
        setErrorHandler(failure -> {
            runFailed = true;
            TaskUtils.LOG_AND_SUPPRESS_ERROR_HANDLER.handleError(failure); // the thread's name says which job
        });
    }

    String job() {
        return job;
    }

    /** How long the current run has taken so far; zero between runs. */
    Duration runningFor() {
        Long started = startedAt;
        return started == null ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - started);
    }

    /** How long ago a run last succeeded, or since the first one began if none has; zero if there was no run yet. */
    Duration sinceSuccess() {
        Long succeeded = succeededAt;
        return succeeded == null ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - succeeded);
    }

    /** Whether the latest run that ended failed. */
    boolean isFailing() {
        return failed;
    }

    @Override
    protected void beforeExecute(Thread thread, Runnable task) {
        super.beforeExecute(thread, task);
        startedAt = System.nanoTime();
        if (succeededAt == null) {
            succeededAt = startedAt;
        }
    }

    @Override
    protected void afterExecute(Runnable task, Throwable failure) {
        failed = runFailed || failure != null;
        if (!failed) {
            succeededAt = System.nanoTime();
        }
        runFailed = false;
        startedAt = null;
        super.afterExecute(task, failure);
    }
}
