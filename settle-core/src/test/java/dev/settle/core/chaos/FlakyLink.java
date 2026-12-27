package dev.settle.core.chaos;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A network link that can fail: a TCP proxy on its own local port. It cuts connections in the
 * middle of whatever they were doing, refuses new ones, holds bytes back, or stops halfway through
 * an answer.
 */
final class FlakyLink implements AutoCloseable {

    private final ServerSocket server;
    private final InetSocketAddress target;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private volatile boolean down;
    private volatile long delayMillis;
    private volatile boolean halfAnswers;

    FlakyLink(String host, int port) throws IOException {
        target = new InetSocketAddress(host, port);
        server = new ServerSocket(0, 100, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(this::accept);
    }

    int port() {
        return server.getLocalPort();
    }

    /** Resets every connection, as when a router restarts. New ones work. */
    void cut() {
        open.forEach(FlakyLink::reset);
    }

    /** Cuts everything and refuses connections until {@link #heal}. */
    void takeDown() {
        down = true;
        cut();
    }

    /** Holds back everything sent from now on for this long. */
    void delay(long millis) {
        delayMillis = millis;
    }

    /**
     * Passes on an answer's headers and the first byte of its body, and then nothing more on that
     * connection. It stays open and silent, also after {@link #heal}, until someone closes it.
     */
    void stallAnswers() {
        halfAnswers = true;
    }

    void heal() {
        down = false;
        halfAnswers = false;
        delayMillis = 0;
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                if (down) {
                    reset(client);
                } else {
                    Thread.ofVirtual().start(() -> connect(client));
                }
            } catch (IOException e) {
                // Closed, or the client gave up first.
            }
        }
    }

    private void connect(Socket client) {
        Socket upstream = new Socket();
        open.add(client);
        open.add(upstream);
        try {
            upstream.connect(target, 1_000);
            client.setTcpNoDelay(true);
            upstream.setTcpNoDelay(true);
            Thread answers = Thread.ofVirtual().start(() -> copy(upstream, client, true));
            copy(client, upstream, false);
            answers.join();
        } catch (IOException e) {
            reset(client);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            open.remove(client);
            open.remove(upstream);
            reset(client);
            reset(upstream);
        }
    }

    private void copy(Socket from, Socket to, boolean answers) {
        byte[] buffer = new byte[16_384];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                if (delayMillis > 0) {
                    Thread.sleep(delayMillis);
                }
                int body = answers && halfAnswers ? bodyStart(buffer, read) : read;
                if (body < read) {
                    out.write(buffer, 0, body + 1);
                    in.transferTo(OutputStream.nullOutputStream()); // until either side gives up
                    return;
                }
                out.write(buffer, 0, read);
            }
            to.shutdownOutput();
        } catch (IOException e) {
            reset(from);
            reset(to);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Where the body begins if these bytes contain the end of the headers and some of the body; otherwise their end. */
    private static int bodyStart(byte[] bytes, int length) {
        int end = new String(bytes, 0, length, StandardCharsets.ISO_8859_1).indexOf("\r\n\r\n");
        return end < 0 ? length : end + 4;
    }

    /** Closes with RST rather than an orderly end, so the other side sees a broken connection. */
    private static void reset(Socket socket) {
        try {
            socket.setSoLinger(true, 0);
        } catch (SocketException e) {
            // Already closed.
        }
        try {
            socket.close();
        } catch (IOException e) {
            // Nothing left to close.
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
        cut();
    }
}
