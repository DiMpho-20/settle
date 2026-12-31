package dev.settle.core.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Gives a visitor a session as a guest. What a guest may do is decided in {@link WebSecurity}. */
@RestController
class GuestLogin {

    record Options(boolean guest) {}

    private final SecuritySettings security;
    private final GuestSettings settings;
    private final JdbcClient jdbc;
    private final Clock clock;

    GuestLogin(SecuritySettings security, GuestSettings settings, JdbcClient jdbc, Clock clock) {
        if (security.enabled() && settings.enabled() && Guests.NAME.equalsIgnoreCase(security.operatorUsername())) {
            throw new IllegalStateException("settle.security.operator-username must not be \"guest\" while guests are let in");
        }
        this.security = security;
        this.settings = settings;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** What the sign-in page offers. */
    @GetMapping("/login/options")
    Options options() {
        return new Options(offered());
    }

    /**
     * Starts a guest session, always a new one, so that nobody can hand a visitor a session they know.
     * 404 if guests are not let in, 429 while there are too many of them.
     */
    @PostMapping("/login/guest")
    ResponseEntity<Void> enter(HttpServletRequest request, HttpServletResponse response) {
        if (!offered()) {
            return ResponseEntity.notFound().build();
        }
        if (guests() >= settings.maxSessions()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "60").build();
        }
        HttpSession before = request.getSession(false);
        if (before != null) {
            before.invalidate();
        }
        HttpSession session = request.getSession(true);
        session.setMaxInactiveInterval(Math.toIntExact(settings.sessionTimeout().toSeconds()));
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(Guests.NAME, null,
                AuthorityUtils.createAuthorityList("ROLE_" + Guests.ROLE)));
        new HttpSessionSecurityContextRepository().saveContext(context, request, response);
        return ResponseEntity.noContent().build();
    }

    private boolean offered() {
        return security.enabled() && settings.enabled();
    }

    /** Sessions are in the database, so this counts the guests of every instance. */
    private long guests() {
        return jdbc.sql("SELECT count(*) FROM spring_session WHERE principal_name = ? AND expiry_time > ?")
                .params(Guests.NAME, clock.millis()).query(Long.class).single();
    }
}
