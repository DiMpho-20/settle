package dev.settle.core.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.event.AbstractAuthenticationEvent;
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/** Applies the {@link LoginThrottle} to every request that brings a password. */
class LoginThrottleFilter extends OncePerRequestFilter implements ApplicationListener<AbstractAuthenticationEvent> {

    private static final Logger log = LoggerFactory.getLogger(LoginThrottleFilter.class);

    private final LoginThrottle throttle;
    private final RequestMatcher bringsAPassword;

    LoginThrottleFilter(LoginThrottle throttle, RequestMatcher bringsAPassword) {
        this.throttle = throttle;
        this.bringsAPassword = bringsAPassword;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Duration pause = bringsAPassword.matches(request) ? throttle.pauseFor(request.getRemoteAddr()) : Duration.ZERO;
        if (pause.isZero()) {
            chain.doFilter(request, response);
            return;
        }
        long seconds = pause.plusMillis(999).toSeconds();
        response.setStatus(429);
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write("""
                {"type":"https://settle.dev/problems/too-many-failed-logins","title":"Too many failed logins","status":429,\
                "detail":"too many failed logins from this address; try again in %d s"}""".formatted(seconds));
    }

    @Override
    public void onApplicationEvent(AbstractAuthenticationEvent event) {
        if (!(event.getAuthentication().getDetails() instanceof WebAuthenticationDetails from)) {
            return;
        }
        if (event instanceof AuthenticationFailureBadCredentialsEvent) {
            throttle.failed(from.getRemoteAddress());
            if (!throttle.pauseFor(from.getRemoteAddress()).isZero()) {
                log.warn("Repeated failed logins from {}", from.getRemoteAddress());
            }
        } else if (event instanceof AuthenticationSuccessEvent && isOperator(event)) {
            // Not for a customer: anybody can become one, and could then clear the count between guesses.
            throttle.succeeded(from.getRemoteAddress());
        }
    }

    private static boolean isOperator(AbstractAuthenticationEvent event) {
        return event.getAuthentication().getAuthorities().stream().anyMatch(a -> ("ROLE_" + WebSecurity.ROLE).equals(a.getAuthority()));
    }
}
