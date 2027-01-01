package dev.settle.core.db;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Hosting platforms hand out the database as one {@code postgres://user:password@host:port/name}
 * string. If {@code SETTLE_DATABASE_URL} holds one, this turns it into the JDBC URL and schema
 * owner credentials that application.yaml expects. Variables set explicitly still win.
 *
 * <p>Of the query, the TLS settings are kept ({@code ?sslmode=require&channel_binding=require},
 * as Neon gives them). PostgreSQL's JDBC driver calls the second {@code channelBinding}, and
 * would silently ignore the other spelling.
 */
public class HostedDatabaseUrl implements EnvironmentPostProcessor {

    static final String VARIABLE = "SETTLE_DATABASE_URL";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String url = environment.getProperty(VARIABLE);
        if (url == null || url.isBlank()) {
            return;
        }
        environment.getPropertySources().addLast(new MapPropertySource("hostedDatabaseUrl", parse(url)));
    }

    static Map<String, Object> parse(String url) {
        URI uri = URI.create(url.trim());
        if (!"postgres".equals(uri.getScheme()) && !"postgresql".equals(uri.getScheme())) {
            throw new IllegalArgumentException(VARIABLE + " must start with postgres://");
        }
        String userInfo = uri.getRawUserInfo();
        if (userInfo == null || !userInfo.contains(":") || uri.getHost() == null) {
            throw new IllegalArgumentException(VARIABLE + " must look like postgres://user:password@host:port/name");
        }
        int colon = userInfo.indexOf(':');
        String database = uri.getPath() == null || uri.getPath().length() < 2 ? "settle" : uri.getPath().substring(1);
        int port = uri.getPort() == -1 ? 5432 : uri.getPort();
        Map<String, Object> properties = new HashMap<>();
        properties.put("SETTLE_DB_URL", "jdbc:postgresql://" + uri.getHost() + ":" + port + "/" + database
                + "?currentSchema=settle" + tlsSettings(uri.getRawQuery()));
        properties.put("SETTLE_DB_OWNER", decode(userInfo.substring(0, colon)));
        properties.put("SETTLE_DB_OWNER_PASSWORD", decode(userInfo.substring(colon + 1)));
        return properties;
    }

    private static String tlsSettings(String query) {
        if (query == null) {
            return "";
        }
        StringBuilder kept = new StringBuilder();
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals < 1) {
                continue;
            }
            String name = decode(pair.substring(0, equals));
            String value = decode(pair.substring(equals + 1));
            if (!value.matches("[a-z-]+")) {
                continue;
            }
            switch (name) {
                case "sslmode" -> kept.append("&sslmode=").append(value);
                case "channel_binding", "channelBinding" -> kept.append("&channelBinding=").append(value);
                default -> { }
            }
        }
        return kept.toString();
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
