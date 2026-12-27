package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

/**
 * Nobody can make Settle hold a large body in memory. The requests are written by hand, because an
 * HTTP client would not show how much of the body Settle had asked for when it answered.
 */
@IntegrationTest
@TestPropertySource(properties = {
        "settle.security.enabled=true",
        "settle.security.operator-username=operator",
        "settle.security.operator-password=correct horse battery",
        "settle.security.participant-token=bank-secret"})
class RequestLimitsTest {

    static final String REPORTS = "/participants/SIMA/status-reports";
    static final String TOKEN = "Settle-Participant-Token: bank-secret\r\n";
    static final String LOGIN = "Authorization: Basic " + Base64.getEncoder()
            .encodeToString("operator:correct horse battery".getBytes(StandardCharsets.UTF_8)) + "\r\n";
    static final int LIMIT = 64 * 1024;

    @LocalServerPort
    int port;

    /** The body never comes, so an answer proves that Settle did not wait for it. */
    @ParameterizedTest
    @ValueSource(strings = {"Content-Length: 1000", "Transfer-Encoding: chunked"})
    void aReportWithoutTheTokenIsRefusedBeforeItsBodyIsRead(String length) throws Exception {
        assertThat(answer(REPORTS, length + "\r\n", "")).startsWith("HTTP/1.1 401");
        assertThat(answer(REPORTS, "Settle-Participant-Token: wrong\r\n" + length + "\r\n", "")).startsWith("HTTP/1.1 401");
    }

    @Test
    void aBodyThatSaysItIsTooLargeIsRefusedUnread() throws Exception {
        String tooLong = "Content-Length: " + (LIMIT + 1) + "\r\n";
        for (String answer : new String[] {answer(REPORTS, TOKEN + tooLong, ""), answer("/payments", LOGIN + tooLong, ""),
                answer(REPORTS, "Content-Length: 100000000\r\n", "")}) {
            assertThat(answer).startsWith("HTTP/1.1 413").contains("application/problem+json", "request-too-large");
        }
    }

    /** Without a length, the only way to know is to count. */
    @ParameterizedTest
    @ValueSource(strings = {REPORTS, "/payments"})
    void aBodyThatTurnsOutToBeTooLargeIsRefused(String path) throws Exception {
        String chunk = Integer.toHexString(LIMIT + 1) + "\r\n" + " ".repeat(LIMIT + 1) + "\r\n";
        assertThat(answer(path, TOKEN + LOGIN + "Idempotency-Key: large\r\nTransfer-Encoding: chunked\r\n", chunk))
                .startsWith("HTTP/1.1 413").contains("application/problem+json", "request-too-large");
    }

    @Test
    void aBodyOfExactlyTheLimitIsRead() throws Exception {
        String body = "{" + " ".repeat(LIMIT - 2) + "}";
        assertThat(answer(REPORTS, TOKEN + "Content-Length: " + LIMIT + "\r\n", body)).startsWith("HTTP/1.1 400");
    }

    /** The answer to a POST of which only {@code sent} is ever written, or a timeout after five seconds. */
    private String answer(String path, String headers, String sent) throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n" + headers + "\r\n" + sent)
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder answer = new StringBuilder();
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                answer.append(line).append('\n');
                if (line.contains("\"type\"") || (line.isEmpty() && answer.indexOf("problem+json") < 0)) {
                    break;
                }
            }
            return answer.toString();
        }
    }
}
