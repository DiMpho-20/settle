package dev.settle.core.security;

import dev.settle.core.customers.Customers;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * A login guards everything except the health check, the homepage, the pages to log in and sign up,
 * and the participant callback (which has its own token). Browsers sign in with a form and get a
 * session protected by a CSRF token; scripts such as {@code demo.sh} use HTTP Basic.
 *
 * <p>If guests are let in, they may send exactly the requests in {@link #GUEST_MAY_READ} and
 * {@link #GUEST_MAY_DO}. A customer may use their own account under {@code /me}, and where guests are
 * let in also what a guest may, with the same things left out. Everything that is not listed is for the
 * operator, so a new endpoint is closed to both by itself.
 */
@Configuration
class WebSecurity {

    static final String ROLE = "OPERATOR";
    static final String CUSTOMER = "CUSTOMER";

    static final String OVERVIEW = "/console/overview.html";
    private static final String ACCOUNT = "/account/index.html";

    /** The homepage and the sign-up page. Each file is named, so that one added later is not public by accident. */
    static final String[] HOMEPAGE = {"/", "/home/index.html", "/home/home.css", "/home/home.js", "/home/flow.js",
            "/home/sign-up.html", "/home/sign-up.js", "/home/card.css", "/home/call.js", "/home/api.css"};

    /** What the console's pages load. {@link Guests} says what is left out of the answers. */
    static final String[] GUEST_MAY_READ = {"/console/*", "/session", "/ops/overview", "/ops/banks", "/ops/banks/*/messages",
            "/ops/desk", "/ops/payments/*/history",
            "/ops/incoming-payments", "/ops/incoming-payments/*", "/ops/ledger-entries/*", "/ops/settlement-cycles", "/ops/settlement-cycles/*",
            "/ops/reconciliation-exceptions", "/ops/refused-statements", "/sim/banks", "/sim/lab", "/sim/lab/runs/*/books",
            "/payments", "/accounts", "/accounts/*", "/accounts/*/statement"};

    /** What a guest may start. Runs of the lab use money of their own, and {@link GuestAccounts} limits the others. */
    static final String[] GUEST_MAY_DO = {"/sim/lab/runs", "/sim/accounts", "/sim/accounts/*/deposits", "/payments"};

    /** What Settle can do, for people who write programs. The repository has the same, and every request still asks who sends it. */
    static final String[] API_DESCRIPTION = {"/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs", "/v3/api-docs/**"};

    /** Requests made by the console's own JavaScript get a plain 401 instead of a redirect. */
    private static final RequestMatcher CONSOLE_FETCH = request -> "fetch".equals(request.getHeader("X-Requested-With"));

    private static final RequestMatcher BASIC_AUTH = request -> {
        String header = request.getHeader("Authorization");
        return header != null && header.regionMatches(true, 0, "Basic ", 0, 6);
    };

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, SecuritySettings settings, GuestSettings guests,
                                            LoginThrottleFilter throttle) throws Exception {
        if (!settings.enabled()) {
            http.authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                    .csrf(csrf -> csrf.disable());
            return http.build();
        }
        http.addFilterBefore(throttle, UsernamePasswordAuthenticationFilter.class);
        String[] mayRead = guests.enabled() ? new String[] {ROLE, Guests.ROLE, CUSTOMER} : new String[] {ROLE};
        http.authorizeHttpRequests(requests -> requests
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/error").permitAll()
                        .requestMatchers("/console/login.html", "/console/login.js", "/console/common.js", "/home/entry.css", "/home/flower.js",
                                "/console/schibsted-grotesk.woff2", "/console/schibsted-grotesk-OFL.txt").permitAll()
                        .requestMatchers(HttpMethod.GET, HOMEPAGE).permitAll()
                        .requestMatchers(HttpMethod.GET, API_DESCRIPTION).permitAll()
                        // Checked by ParticipantTokenCheck: banks have a token, not a login.
                        .requestMatchers("/participants/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/login/options").permitAll()
                        .requestMatchers(HttpMethod.POST, "/login/guest", "/sign-up").permitAll()
                        .requestMatchers("/me", "/me/**", "/account/**").hasRole(CUSTOMER)
                        .requestMatchers(HttpMethod.GET, GUEST_MAY_READ).hasAnyRole(mayRead)
                        .requestMatchers(HttpMethod.POST, GUEST_MAY_DO).hasAnyRole(mayRead)
                        .anyRequest().hasRole(ROLE))
                // A new session at every login, so that nothing of a guest's session outlives it.
                .sessionManagement(session -> session.sessionFixation(fixation -> fixation.newSession()))
                .formLogin(form -> form
                        .loginPage("/console/login.html")
                        .loginProcessingUrl("/login")
                        .successHandler(everyoneToTheirOwnPages())
                        // Spring's own handler would keep the attempt in the session, and that is stored in the database.
                        .failureHandler((request, response, error) -> response.sendRedirect("/console/login.html?error"))
                        .permitAll())
                .logout(logout -> logout.logoutUrl("/logout").logoutSuccessUrl("/console/login.html?signed-out"))
                .httpBasic(Customizer.withDefaults())
                .exceptionHandling(errors -> errors
                        .accessDeniedHandler(WebSecurity::sendHomeOrRefuse)
                        .defaultAuthenticationEntryPointFor(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), CONSOLE_FETCH))
                // The console reads the XSRF-TOKEN cookie and sends it back as a header. Scripts
                // using Basic hold no session cookie, so there is nothing to forge.
                .csrf(csrf -> csrf.spa()
                        .ignoringRequestMatchers("/participants/**")
                        .ignoringRequestMatchers(BASIC_AUTH));
        return http.build();
    }

    /** An operator goes on to the page they asked for. A customer starts at their own account. */
    private static AuthenticationSuccessHandler everyoneToTheirOwnPages() {
        var toThePageAskedFor = new SavedRequestAwareAuthenticationSuccessHandler();
        toThePageAskedFor.setDefaultTargetUrl(OVERVIEW);
        return (request, response, login) -> {
            if (has(login, CUSTOMER)) {
                response.sendRedirect(ACCOUNT);
            } else {
                toThePageAskedFor.onAuthenticationSuccess(request, response, login);
            }
        };
    }

    /** Somebody who opens one of Settle's pages that is not for them gets their own instead. Everything else is refused. */
    private static void sendHomeOrRefuse(HttpServletRequest request, HttpServletResponse response, AccessDeniedException refused)
            throws IOException, ServletException {
        Authentication login = SecurityContextHolder.getContext().getAuthentication();
        String path = request.getServletPath();
        boolean page = "GET".equals(request.getMethod()) && (path.startsWith("/console/") || path.startsWith("/account/")) && path.endsWith(".html");
        if (page && has(login, CUSTOMER)) {
            response.sendRedirect(ACCOUNT);
        } else if (page && has(login, ROLE) && path.equals(ACCOUNT)) {
            response.sendRedirect(OVERVIEW);
        } else {
            new AccessDeniedHandlerImpl().handle(request, response, refused);
        }
    }

    private static boolean has(Authentication login, String role) {
        return login != null && login.getAuthorities().stream().anyMatch(authority -> ("ROLE_" + role).equals(authority.getAuthority()));
    }

    @Bean
    LoginThrottle failedLogins(Clock clock) {
        return new LoginThrottle(clock);
    }

    @Bean
    LoginThrottleFilter loginThrottle(LoginThrottle throttle) {
        return new LoginThrottleFilter(throttle, new OrRequestMatcher(BASIC_AUTH,
                request -> "POST".equals(request.getMethod()) && "/login".equals(request.getServletPath())));
    }

    /** It belongs in the security filter chain only, not in front of every request a second time. */
    @Bean
    FilterRegistrationBean<LoginThrottleFilter> loginThrottleOnlyInTheChain(LoginThrottleFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    /**
     * The operator by user name, customers by email. A customer's session goes by their id, because
     * sessions are stored in the database and the email belongs in one table only.
     */
    @Bean
    UserDetailsService people(SecuritySettings settings, PasswordEncoder encoder, Customers customers) {
        if (!settings.enabled()) {
            return new InMemoryUserDetailsManager();
        }
        UserDetailsService operators = new InMemoryUserDetailsManager(User.withUsername(settings.operatorUsername())
                .password(encoder.encode(settings.operatorPassword()))
                .roles(ROLE)
                .build());
        return name -> {
            try {
                return operators.loadUserByUsername(name);
            } catch (UsernameNotFoundException e) {
                return customers.credentials(name)
                        .map(customer -> User.withUsername(customer.id().toString()).password(customer.passwordHash()).roles(CUSTOMER).build())
                        .orElseThrow(() -> e);
            }
        };
    }
}
