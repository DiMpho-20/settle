package dev.settle.core.invariants;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Checks a database from the command line: {@code java -jar settle-core.jar --check-invariants}.
 * It uses the application's database settings but starts nothing else: no migrations, no web
 * server, no background work. It only reads.
 *
 * <p>{@code --migrate} brings the database to this version first. That is for a restored copy of a
 * database that an earlier version wrote; without it such a database is refused.
 *
 * <p>{@code --stuck-after=10m} also reports payments and messages unfinished for that long. Exit
 * code 0 means every check passed, 1 that something was found, 2 that the check could not run.
 */
public final class InvariantCheckCommand {

    static final String FLAG = "--check-invariants";
    private static final String MIGRATE = "--migrate";
    private static final String STUCK_AFTER = "--stuck-after=";
    private static final int MAX_ROWS_SHOWN = 20;

    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class,
            JdbcClientAutoConfiguration.class})
    @Import(InvariantChecker.class)
    static class DatabaseOnly {}

    @Import(DatabaseOnly.class)
    @ImportAutoConfiguration(FlywayAutoConfiguration.class)
    static class WithMigrations {}

    private InvariantCheckCommand() {}

    public static boolean requestedBy(String[] args) {
        return Arrays.asList(args).contains(FLAG);
    }

    public static int run(String[] args, PrintStream out) {
        try {
            Duration limit = Arrays.stream(args).filter(arg -> arg.startsWith(STUCK_AFTER)).findFirst()
                    .map(arg -> DurationStyle.detectAndParse(arg.substring(STUCK_AFTER.length()))).orElse(null);
            var application = new SpringApplicationBuilder(Arrays.asList(args).contains(MIGRATE) ? WithMigrations.class : DatabaseOnly.class).web(WebApplicationType.NONE)
                    .bannerMode(Banner.Mode.OFF)
                    .properties("logging.level.root=WARN", "spring.datasource.hikari.read-only=true");
            try (var context = application.run(args)) {
                String older = olderThanThisVersion(context.getBean(JdbcClient.class));
                if (older != null) {
                    out.println(older);
                    return 2;
                }
                return report(context.getBean(InvariantChecker.class), limit, out);
            }
        } catch (RuntimeException e) {
            out.println("The check could not run: " + e.getMessage());
            return 2;
        }
    }

    /** The checks are written for the tables of this version. */
    private static String olderThanThisVersion(JdbcClient jdbc) {
        int newest;
        try {
            newest = Arrays.stream(new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*__*.sql"))
                    .map(Resource::getFilename).mapToInt(name -> Integer.parseInt(name.substring(1, name.indexOf("__")))).max().orElseThrow();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        int applied = jdbc.sql("SELECT max(version::int) FROM flyway_schema_history WHERE success").query(Integer.class).single();
        return applied >= newest ? null
                : "The database is at version %d and this Settle needs version %d. Run this on a copy with %s, or start Settle on it once.".formatted(applied, newest, MIGRATE);
    }

    private static int report(InvariantChecker checker, Duration limit, PrintStream out) {
        int failed = 0;
        for (InvariantChecker.Check check : InvariantChecker.CHECKS) {
            failed += print(check, checker.run(check, Map.of()), out) ? 0 : 1;
        }
        if (limit != null) {
            for (InvariantChecker.Check check : InvariantChecker.LIVENESS_CHECKS) {
                failed += print(check, checker.run(check, Map.of("limit", limit.toMillis())), out) ? 0 : 1;
            }
        }
        out.println(failed == 0 ? "All checks passed." : failed + " check(s) failed.");
        return failed == 0 ? 0 : 1;
    }

    private static boolean print(InvariantChecker.Check check, List<Violation> found, PrintStream out) {
        out.printf("%-4s %-3s %s%n", found.isEmpty() ? "ok" : "FAIL", check.id(), (found.isEmpty() ? "none: " : found.size() + " found: ") + check.description());
        found.stream().limit(MAX_ROWS_SHOWN).forEach(violation -> out.println("          " + violation.detail()));
        if (found.size() > MAX_ROWS_SHOWN) {
            out.println("          and " + (found.size() - MAX_ROWS_SHOWN) + " more");
        }
        return found.isEmpty();
    }
}
