package dev.settle.core.security;

import dev.settle.core.customers.SignUpSettings;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URI;
import java.time.Clock;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.SavedRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Gives a visitor a session as a guest. What a guest may do is decided in {@link WebSecurity}. */
@RestController
class GuestLogin {

    /**
     * @param login false if this copy of Settle runs without one and is open to everybody who reaches it
     * @param signUp whether somebody new can open an account
     */
    record Options(boolean guest, boolean login, boolean signUp) {}

    private final SecuritySettings security;
    private final GuestSettings settings;
    private final SignUpSettings signUp;
    private final JdbcClient jdbc;
    private final Clock clock;

    GuestLogin(SecuritySettings security, GuestSettings settings, SignUpSettings signUp, JdbcClient jdbc, Clock clock) {
        if (security.enabled() && settings.enabled() && Guests.NAME.equalsIgnoreCase(security.operatorUsername())) {
            throw new IllegalStateException("settle.security.operator-username must not be \"guest\" while guests are let in");
        }
        this.security = security;
        this.settings = settings;
        this.signUp = signUp;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** What the sign-in page offers. */
    @GetMapping("/login/options")
    Options options() {
        return new Options(offered(), security.enabled(), security.enabled() && signUp.enabled());
    }

    /**
     * Starts a guest session, always a new one, so that nobody can hand a visitor a session they know.
     * The answer names the page they asked for before, or else the overview.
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
        SavedRequest wanted = new HttpSessionRequestCache().getRequest(request, response); // kept in the session that ends here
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
        String page = wanted == null ? "" : URI.create(wanted.getRedirectUrl()).getPath();
        return ResponseEntity.noContent().header("Location", page.startsWith("/console/") ? page : WebSecurity.OVERVIEW).build();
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
