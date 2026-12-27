package dev.settle.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** The bank may be reachable from the internet too, so it does not hold large bodies in memory either. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RequestLimitTest {

    static final String TOO_LARGE = "{" + " ".repeat(64 * 1024) + "}";

    @LocalServerPort
    int port;

    @Test
    void largeBodiesAreRefusedWithAndWithoutALength() {
        RestClient http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> {}).build();

        assertThat(put(http, TOO_LARGE)).isEqualTo(413);
        assertThat(put(http, new InputStreamResource(new ByteArrayInputStream(TOO_LARGE.getBytes())))).isEqualTo(413);
        assertThat(put(http, "{}")).isEqualTo(200);
    }

    private static int put(RestClient http, Object body) {
        return http.put().uri("/admin/behaviour").contentType(MediaType.APPLICATION_JSON).body(body).retrieve()
                .toBodilessEntity().getStatusCode().value();
    }
}
