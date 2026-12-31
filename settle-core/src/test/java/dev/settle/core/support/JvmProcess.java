package dev.settle.core.support;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.web.client.RestClient;

/** An application in its own operating system process, so that killing it is a real kill. */
public final class JvmProcess implements AutoCloseable {

    private final Class<?> main;
    private final int port;
    private final Map<String, String> settings;
    private final File log;
    private volatile Process process;

    public JvmProcess(Class<?> main, int port, Map<String, String> settings, Path log) {
        this.main = main;
        this.port = port;
        this.settings = settings;
        this.log = log.toFile();
    }

    /** Starts it without waiting. {@code extra} settings apply to this start only. */
    public synchronized void start(Map<String, String> extra) {
        List<String> command = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"),
                "-Xmx384m", "-XX:TieredStopAtLevel=1", "-cp", System.getProperty("java.class.path"), main.getName(),
                "--server.port=" + port));
        settings.forEach((key, value) -> command.add("--" + key + "=" + value));
        extra.forEach((key, value) -> command.add("--" + key + "=" + value));
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code kill -9}: no shutdown hooks, no goodbyes. */
    public synchronized void kill() {
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            try {
                process.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isAlive() {
        return process != null && process.isAlive();
    }

    public int exitCode() {
        return process.exitValue();
    }

    public boolean isReady() {
        try {
            return isAlive() && RestClient.create(url()).get().uri("/actuator/health").retrieve()
                    .toBodilessEntity().getStatusCode().is2xxSuccessful();
        } catch (RuntimeException e) {
            return false;
        }
    }

    public boolean awaitReady(Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        while (isAlive() && System.nanoTime() < deadline) {
            if (isReady()) {
                return true;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    public String url() {
        return "http://localhost:" + port;
    }

    @Override
    public void close() {
        kill();
    }
}
