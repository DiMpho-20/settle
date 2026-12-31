package dev.settle.core.support;

import dev.settle.simulator.CrashSwitch;
import dev.settle.simulator.ParticipantSimulatorApplication;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * The simulated bank as its own application, listening on its own port, that can crash and be
 * started again with the books it had. It shares only the JVM with the test.
 */
public final class SimulatedBankProcess implements AutoCloseable {

    /** What settle-core brings to the shared classpath that the bank does not have: a database and a login. */
    public static final String NOT_FOR_THE_BANK = String.join(",",
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration");

    private final String code;
    private final List<String> accounts;
    private final Path journal;
    private final String settleUrl;
    private final Map<String, Object> extra = new HashMap<>();
    private volatile ConfigurableApplicationContext context;

    public SimulatedBankProcess(String code, List<String> accounts, Path journal, String settleUrl) {
        this.code = code;
        this.accounts = accounts;
        this.journal = journal;
        this.settleUrl = settleUrl;
    }

    /** Adds a setting of the simulator, for example {@code sim.profile}. Call it before {@link #start}. */
    public SimulatedBankProcess with(String setting, String value) {
        extra.put(setting, value);
        return this;
    }

    public SimulatedBankProcess start() {
        context = new SpringApplicationBuilder(ParticipantSimulatorApplication.class)
                .properties(Map.of(
                        // Ignore settle-core's application.yaml, which is on the same classpath.
                        "spring.config.name", "simulator-e2e",
                        "spring.autoconfigure.exclude", NOT_FOR_THE_BANK,
                        "server.port", "0",
                        "server.shutdown", "immediate",
                        "sim.bank-code", code,
                        "sim.settle-url", settleUrl,
                        "sim.report-delay", "50ms",
                        "sim.accounts", String.join(",", accounts),
                        "sim.journal", journal == null ? "" : journal.toString()))
                .properties(extra)
                .run();
        ConfigurableApplicationContext crashing = context;
        context.getBean(CrashSwitch.class).replaceAction(() -> {
            // Halting would take the test down too. Stop the server under the open request instead,
            // and never return, so nothing after the crash point runs.
            Thread.ofPlatform().start(crashing::close);
            while (true) {
                LockSupport.park();
            }
        });
        return this;
    }

    public boolean isRunning() {
        return context != null && context.isActive();
    }

    public String url() {
        return "http://localhost:" + context.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    /** Sets the bank's behaviour, for example {@code Map.of("instructionFault", "LOSE")}. */
    public void behave(Map<String, Object> behaviour) {
        http().put().uri("/admin/behaviour").contentType(MediaType.APPLICATION_JSON).body(behaviour)
                .retrieve().toBodilessEntity();
    }

    public long balance(String account) {
        Map<?, ?> body = http().get().uri("/accounts/{a}", account).retrieve().body(Map.class);
        return ((Number) body.get("balanceMinorUnits")).longValue();
    }

    private RestClient http() {
        return RestClient.builder().baseUrl(url())
                .defaultHeader("Settle-Participant-Token", extra.getOrDefault("sim.settle-token", "").toString()).build();
    }

    @Override
    public void close() {
        if (context != null) {
            context.close();
        }
    }
}
