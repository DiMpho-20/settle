package dev.settle.core.instances;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.SettleApplication;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** Who has signed in is known to every instance, so it does not matter which one gets the next request. */
class SharedSessionTest {

    final HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

    @Test
    void aLoginAndALogoutCountAtEveryInstance() throws Exception {
        try (IsolatedDatabase database = IsolatedDatabase.create(1);
             var first = settle(database); var second = settle(database)) {
            assertThat(get(second, "/session").statusCode()).isEqualTo(401);

            get(first, "/console/login.html");
            assertThat(post(first, "/login", "username=operator&password=correct+horse+battery").statusCode()).isEqualTo(302);
            assertThat(get(second, "/session").body()).contains("\"user\":\"operator\"");

            post(second, "/logout", "");
            assertThat(get(first, "/session").statusCode()).isEqualTo(401);
            assertThat(database.jdbc().sql("SELECT count(*) FROM spring_session WHERE principal_name IS NOT NULL")
                    .query(Long.class).single()).isZero();
        }
    }

    private static ConfigurableApplicationContext settle(IsolatedDatabase database) {
        return new SpringApplicationBuilder(SettleApplication.class).run("--server.port=0",
                "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name()),
                "--settle.security.enabled=true", "--settle.security.operator-username=operator",
                "--settle.security.operator-password=correct horse battery", "--settle.security.participant-token=bank-secret");
    }

    private HttpResponse<String> get(ConfigurableApplicationContext settle, String path) throws Exception {
        return browser.send(request(settle, path).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(ConfigurableApplicationContext settle, String path, String form) throws Exception {
        String token = ((CookieManager) browser.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("XSRF-TOKEN")).map(HttpCookie::getValue).findFirst().orElse("");
        return browser.send(request(settle, path).header("X-XSRF-TOKEN", token)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Cookies go by host and not by port, so both instances get the same ones, as behind a load balancer. */
    private static HttpRequest.Builder request(ConfigurableApplicationContext settle, String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:"
                + settle.getEnvironment().getProperty("local.server.port") + path)).header("X-Requested-With", "fetch");
    }
}
