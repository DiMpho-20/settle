package dev.settle.core.concurrency;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

/**
 * Runs N tasks that all start at the same instant (behind a latch) to maximise contention.
 * Returns the failures instead of throwing, so tests can assert on expected rejections.
 */
final class ConcurrentRunner {

    private ConcurrentRunner() {}

    record Outcome(int succeeded, List<Throwable> failures, long elapsedNanos) {}

    static Outcome run(int tasks, IntConsumer task) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(tasks);
        CountDownLatch ready = new CountDownLatch(tasks);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            int index = i;
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await();
                task.accept(index);
                return null;
            }));
        }
        ready.await();
        long began = System.nanoTime();
        start.countDown();

        int succeeded = 0;
        List<Throwable> failures = new ArrayList<>();
        for (Future<?> future : futures) {
            try {
                future.get(60, TimeUnit.SECONDS);
                succeeded++;
            } catch (java.util.concurrent.ExecutionException e) {
                failures.add(e.getCause());
            } catch (java.util.concurrent.TimeoutException e) {
                failures.add(e);
            }
        }
        long elapsed = System.nanoTime() - began;
        executor.shutdownNow();
        return new Outcome(succeeded, failures, elapsed);
    }
}
