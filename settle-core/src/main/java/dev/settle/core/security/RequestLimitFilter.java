package dev.settle.core.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Applies the {@link RequestLimiter}. It comes before the session and the login, which already need
 * the database.
 *
 * <p>Banks are not counted. A request to {@code /participants} without the bank's token is refused
 * before it reaches the database, and with the token it comes from a bank, which has to be heard.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 4) // after the correlation id and the size limit, before the session
class RequestLimitFilter extends OncePerRequestFilter {

    /** They read whole tables. */
    private static final Pattern CHECKS = Pattern.compile("/ops/invariants|/sim/lab/runs/[^/]+/books");

    private final boolean enabled;
    private final RequestLimiter limiter;
    private final Counter refused;

    @Autowired
    RequestLimitFilter(RequestLimits limits, SecuritySettings security, MeterRegistry metrics) {
        this.enabled = limits.enabled() == null ? security.enabled() : limits.enabled();
        this.limiter = new RequestLimiter(limits, System::nanoTime);
        this.refused = Counter.builder("settle.http.requests.refused")
                .description("Requests refused because their address sent too many").register(metrics);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !enabled || request.getServletPath().startsWith("/participants/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try (RequestLimiter.Admission admission = limiter.admit(request.getRemoteAddr(), kind(request))) {
            if (admission.granted()) {
                chain.doFilter(request, response);
                return;
            }
            refused.increment();
            long seconds = Math.max(1, admission.retryAfter().plusMillis(999).toSeconds());
            response.setStatus(429);
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.getWriter().write("""
                    {"type":"https://settle.dev/problems/too-many-requests","title":"Too many requests","status":429,\
                    "detail":"Too many requests from your address. Try again in %d s"}""".formatted(seconds));
        }
    }

    private static RequestLimiter.Kind kind(HttpServletRequest request) {
        if (CHECKS.matcher(request.getServletPath()).matches()) {
            return RequestLimiter.Kind.CHECK;
        }
        return switch (request.getMethod()) {
            case "GET", "HEAD", "OPTIONS" -> RequestLimiter.Kind.READ;
            default -> RequestLimiter.Kind.CHANGE;
        };
    }
}
