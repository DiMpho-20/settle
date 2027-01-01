package dev.settle.core.customers;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Somebody with a browser of their own: cookies, the CSRF token, and no redirects followed. */
public final class Visitor {

    private final int port;
    private final CookieManager cookies = new CookieManager();
    private final HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).followRedirects(HttpClient.Redirect.NEVER).build();

    public Visitor(int port) {
        this.port = port;
    }

    public HttpResponse<String> get(String path) throws Exception {
        return send("GET", path, null, UUID.randomUUID().toString());
    }

    public HttpResponse<String> post(String path, String json) throws Exception {
        return send("POST", path, json, UUID.randomUUID().toString());
    }

    public HttpResponse<String> send(String method, String path, String json, String idempotencyKey) throws Exception {
        return browser.send(request(path).header("Content-Type", "application/json").header("Idempotency-Key", idempotencyKey)
                .header("X-Requested-With", "fetch")
                .method(method, json == null ? BodyPublishers.noBody() : BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    public HttpResponse<String> signUp(String firstName, String email, String password) throws Exception {
        if (token().isEmpty()) {
            get("/home/sign-up.html"); // sets the XSRF-TOKEN cookie
        }
        return post("/sign-up", "{\"firstName\":\"%s\",\"email\":\"%s\",\"password\":\"%s\"}".formatted(firstName, email, password));
    }

    /** @return where the browser is sent next */
    public String logIn(String name, String password) throws Exception {
        get("/console/login.html");
        HttpResponse<String> answer = browser.send(request("/login").header("Content-Type", "application/x-www-form-urlencoded")
                .POST(BodyPublishers.ofString("username=" + URLEncoder.encode(name, StandardCharsets.UTF_8)
                        + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8))).build(), HttpResponse.BodyHandlers.ofString());
        return answer.headers().firstValue("Location").map(to -> to.replaceFirst("^https?://[^/]+", "")).orElse("status " + answer.statusCode());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("X-XSRF-TOKEN", token());
    }

    private String token() {
        return cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                .map(HttpCookie::getValue).findFirst().orElse("");
    }
}
