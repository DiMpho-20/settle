package dev.settle.core.customers;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/** How often somebody can sign up and guess. The counts are in memory, so each test has them for itself. */
@IntegrationTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
@TestPropertySource(properties = {
        "settle.security.enabled=true",
        "settle.security.operator-username=operator",
        "settle.security.operator-password=correct horse battery",
        "settle.security.participant-token=bank-secret",
        "settle.sign-up.per-day=100000"})
class SignUpLimitsTest {

    static final String PASSWORD = "a short sentence works well";

    @LocalServerPort
    int port;

    @Test
    void fiveSignUpsAnHourFromOneAddress() throws Exception {
        Visitor visitor = new Visitor(port);
        for (int i = 0; i < 5; i++) {
            assertThat(visitor.signUp("Thandi", UUID.randomUUID() + "@example.com", "short").statusCode()).as("a mistake is not counted").isEqualTo(422);
            assertThat(visitor.signUp("Thandi", UUID.randomUUID() + "@example.com", PASSWORD).statusCode()).isEqualTo(204);
        }
        HttpResponse<String> sixth = visitor.signUp("Thandi", UUID.randomUUID() + "@example.com", PASSWORD);
        assertThat(sixth.statusCode()).isEqualTo(429);
        assertThat(sixth.body()).contains("too-many-sign-ups");
        assertThat(Integer.parseInt(sixth.headers().firstValue("Retry-After").orElseThrow())).isBetween(3000, 3600);
    }

    /** Here nobody is let in to look around, so a customer has their own account and nothing else. */
    @Test
    void withoutGuestsACustomerDoesNotSeeTheConsole() throws Exception {
        String mine = UUID.randomUUID() + "@example.com";
        Visitor visitor = new Visitor(port);
        visitor.signUp("Thandi", mine, PASSWORD);
        assertThat(visitor.logIn(mine, PASSWORD)).isEqualTo("/account/index.html");
        assertThat(visitor.get("/me").statusCode()).isEqualTo(200);
        for (String closed : new String[] {"/session", "/payments", "/accounts", "/ops/desk", "/sim/banks", "/console/console.css"}) {
            assertThat(visitor.get(closed).statusCode()).as(closed).isEqualTo(403);
        }
        assertThat(visitor.get("/console/desk.html").headers().firstValue("Location")).as("back to their own page").get().asString().endsWith("/account/index.html");
    }

    /** Otherwise four guesses, a login of one's own, and four more guesses would go on for ever. */
    @Test
    void aLoginOfOnesOwnDoesNotBuyMoreGuesses() throws Exception {
        String mine = UUID.randomUUID() + "@example.com";
        Visitor visitor = new Visitor(port);
        visitor.signUp("Thandi", mine, PASSWORD);
        for (int i = 0; i < 4; i++) {
            assertThat(visitor.logIn("operator", "guess number " + i)).contains("error");
        }
        assertThat(visitor.logIn(mine, PASSWORD)).isEqualTo("/account/index.html");
        assertThat(visitor.logIn("operator", "guess number 5")).contains("error");
        assertThat(visitor.logIn("operator", "guess number 6")).isEqualTo("status 429");
    }

    /** Guesses sent at the same moment are counted like guesses one after the other. */
    @Test
    void askingForDeletionManyTimesAtOnceDoesNotBuyMoreGuesses() throws Exception {
        String mine = UUID.randomUUID() + "@example.com";
        Visitor visitor = new Visitor(port);
        visitor.signUp("Thandi", mine, PASSWORD);
        visitor.logIn(mine, PASSWORD);
        List<CompletableFuture<Integer>> guesses = IntStream.range(0, 30).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
            try {
                return visitor.post("/me/deletion", "{\"password\":\"guess number " + i + "\"}").statusCode();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, task -> Thread.ofVirtual().start(task))).toList();
        List<Integer> answers = guesses.stream().map(CompletableFuture::join).toList();
        assertThat(answers).containsOnly(422, 429);
        assertThat(answers).filteredOn(status -> status == 422).as("passwords that were looked at").hasSizeLessThanOrEqualTo(7); // one more after each pause
    }
}
