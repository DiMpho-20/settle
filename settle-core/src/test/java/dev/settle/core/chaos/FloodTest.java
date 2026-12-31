package dev.settle.core.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.SettleApplication;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.JvmProcess;
import dev.settle.core.support.PostgresTestcontainer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** A bank whose payments get no answer sends them again and again, and that must not cost Settle its memory. */
class FloodTest {

    static final int SENDERS = 6_000;

    @Test
    void moreRequestsThanItCanAnswerDoNotEndTheProcess() throws Exception {
        URI database = URI.create(PostgresTestcontainer.jdbcUrl().substring("jdbc:".length()));
        Path log = Files.createDirectories(Path.of("target", "flood")).resolve("settle.log");
        Files.deleteIfExists(log);
        int port = freePort();
        try (IsolatedDatabase isolated = IsolatedDatabase.create(1);
             FlakyLink link = new FlakyLink(database.getHost(), database.getPort());
             JvmProcess settle = new JvmProcess(SettleApplication.class, port, Map.of(
                     "spring.datasource.url", "jdbc:postgresql://localhost:" + link.port() + "/" + isolated.name() + "?currentSchema=settle",
                     "settle.switch.participants[0].code", "SIMA",
                     "settle.switch.participants[0].base-url", "http://localhost:1"), log)) {
            settle.start(Map.of());
            assertThat(settle.awaitReady(Duration.ofSeconds(90))).isTrue();

            link.takeDown(); // so that every request waits for a connection as long as it may
            flood(port, Duration.ofSeconds(20));
            link.heal();

            assertThat(settle.awaitReady(Duration.ofSeconds(30))).as("it answers again").isTrue();
            assertThat(Files.readString(log)).doesNotContain("OutOfMemoryError");
        }
    }

    /** Senders that do not wait for one another: each writes its request, waits a while and starts over. */
    private static void flood(int port, Duration length) throws InterruptedException {
        byte[] request = "GET /participants/SIMA/instructions/MSG-1 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII);
        AtomicBoolean over = new AtomicBoolean();
        try (var senders = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < SENDERS; i++) {
                senders.execute(() -> {
                    while (!over.get()) {
                        try (Socket socket = new Socket()) {
                            socket.connect(new InetSocketAddress("localhost", port), 3_000);
                            socket.setSoTimeout(3_000);
                            socket.getOutputStream().write(request);
                            socket.getInputStream().read();
                        } catch (IOException e) {
                            pause(); // no answer
                        }
                    }
                });
            }
            TimeUnit.SECONDS.sleep(length.toSeconds());
            over.set(true);
        }
    }

    private static void pause() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
