package dev.settle.core.security;

import java.time.Clock;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * One operator login guards everything except the health check, the homepage, the login page
 * and the participant callback (which has its own token). Browsers sign in with a form and get a
 * session protected by a CSRF token; scripts such as {@code demo.sh} use HTTP Basic.
 *
 * <p>If guests are let in, they may send exactly the requests in {@link #GUEST_MAY_READ} and
 * {@link #GUEST_MAY_DO}.
 * Everything that is not listed is for the operator, so a new endpoint is closed to guests by itself.
 */
@Configuration
class WebSecurity {

    static final String ROLE = "OPERATOR";

    /** The homepage. Each file is named, so that one added later is not public by accident. */
    static final String[] HOMEPAGE = {"/", "/home/index.html", "/home/home.css", "/home/home.js", "/home/flow.js"};

    /** What the console's pages load. {@link Guests} says what is left out of the answers. */
    static final String[] GUEST_MAY_READ = {"/console/*", "/session", "/ops/desk", "/ops/payments/*/history",
            "/ops/incoming-payments", "/ops/incoming-payments/*", "/ops/ledger-entries/*", "/ops/settlement-cycles", "/ops/settlement-cycles/*",
            "/ops/reconciliation-exceptions", "/ops/refused-statements", "/sim/banks", "/sim/lab", "/sim/lab/runs/*/books",
            "/payments", "/accounts", "/accounts/*", "/accounts/*/statement"};

    /** What a guest may start. Runs of the lab use money of their own, and {@link GuestAccounts} limits the others. */
    static final String[] GUEST_MAY_DO = {"/sim/lab/runs", "/sim/accounts", "/sim/accounts/*/deposits", "/payments"};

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
        String[] mayRead = guests.enabled() ? new String[] {ROLE, Guests.ROLE} : new String[] {ROLE};
        http.authorizeHttpRequests(requests -> requests
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/error").permitAll()
                        .requestMatchers("/console/login.html", "/console/login.js", "/console/common.js", "/console/console.css",
                                "/console/schibsted-grotesk.woff2", "/console/schibsted-grotesk-OFL.txt").permitAll()
                        .requestMatchers(HttpMethod.GET, HOMEPAGE).permitAll()
                        // Checked by ParticipantTokenCheck: banks have a token, not a login.
                        .requestMatchers("/participants/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/login/options").permitAll()
                        .requestMatchers(HttpMethod.POST, "/login/guest").permitAll()
                        .requestMatchers(HttpMethod.GET, GUEST_MAY_READ).hasAnyRole(mayRead)
                        .requestMatchers(HttpMethod.POST, GUEST_MAY_DO).hasAnyRole(mayRead)
                        .anyRequest().hasRole(ROLE))
                // A new session at every login, so that nothing of a guest's session outlives it.
                .sessionManagement(session -> session.sessionFixation(fixation -> fixation.newSession()))
                .formLogin(form -> form
                        .loginPage("/console/login.html")
                        .loginProcessingUrl("/login")
                        .defaultSuccessUrl("/console/desk.html", false)
                        .failureUrl("/console/login.html?error")
                        .permitAll())
                .logout(logout -> logout.logoutUrl("/logout").logoutSuccessUrl("/console/login.html?signed-out"))
                .httpBasic(Customizer.withDefaults())
                .exceptionHandling(errors -> errors
                        .defaultAuthenticationEntryPointFor(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), CONSOLE_FETCH))
                // The console reads the XSRF-TOKEN cookie and sends it back as a header. Scripts
                // using Basic hold no session cookie, so there is nothing to forge.
                .csrf(csrf -> csrf.spa()
                        .ignoringRequestMatchers("/participants/**")
                        .ignoringRequestMatchers(BASIC_AUTH));
        return http.build();
    }

    @Bean
    LoginThrottleFilter loginThrottle(Clock clock) {
        return new LoginThrottleFilter(new LoginThrottle(clock), new OrRequestMatcher(BASIC_AUTH,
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

    @Bean
    UserDetailsService operators(SecuritySettings settings, PasswordEncoder encoder) {
        if (!settings.enabled()) {
            return new InMemoryUserDetailsManager();
        }
        return new InMemoryUserDetailsManager(User.withUsername(settings.operatorUsername())
                .password(encoder.encode(settings.operatorPassword()))
                .roles(ROLE)
                .build());
    }
}
