package dev.settle.core.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.settle.core.api.EndToEndClient;
import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.support.IncomingMessages;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.PostgresTestcontainer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Currency;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;

/** The scripts an operator uses, run as they are against a real PostgreSQL. */
@IntegrationTest
@Import(IncomingMessages.class)
class BackupAndRestoreTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final String RESTORED = "restored_by_test";

    @TempDir
    Path directory;

    @LocalServerPort
    int port;

    @Autowired
    IncomingMessages incoming;

    @Autowired
    LedgerFixtures fixtures;

    Path backup;

    record Finished(int exitCode, String output) {}

    @BeforeEach
    void somethingToBackUp() {
        backup = directory.resolve("settle.dump");
        var settle = new EndToEndClient(RestClient.create("http://localhost:" + port));
        settle.payOffUs(settle.openAccount("100.00"), "SIMA", "B-100", "Bob", "25.00");
        incoming.receive(IncomingMessages.instruction("SIMA", fixtures.customer(ZAR, 0).code(), "3.00", ZAR));
    }

    @AfterEach
    void dropTheCopy() {
        PostgresTestcontainer.ownerJdbcClient().sql("DROP DATABASE IF EXISTS " + RESTORED).update();
    }

    @Test
    void aRestoredBackupHasEveryRowTheSameRulesAndCorrectBooks() throws Exception {
        backUp();
        Map<String, String> before = contents(PostgresTestcontainer.ownerJdbcClient());

        Finished restored = run("restore.sh", backup.toString(), RESTORED);

        assertThat(restored.exitCode()).as(restored.output()).isZero();
        assertThat(restored.output()).contains("Restored into database " + RESTORED, "the books of " + RESTORED);
        assertThat(contents(as("settle", "settle"))).isEqualTo(before);
        assertThat(before.get("payment")).doesNotStartWith("0 ");
        assertThat(before.get("incoming_payment")).doesNotStartWith("0 ");
        assertThat(before.get("incoming_payment_event")).doesNotStartWith("0 ");

        JdbcClient application = as("settle_app", "settle_app");
        assertThat(new InvariantChecker(application).check()).isEmpty();
        assertThat(catchThrowable(() -> application.sql("DELETE FROM posting").update()))
                .as("the application still may not change history").hasMessageContaining("permission denied");
        assertThat(catchThrowable(() -> as("settle", "settle").sql("DELETE FROM posting").update()))
                .as("and the triggers came along").hasMessageContaining("append only");
    }

    @Test
    void nothingIsRestoredFromADamagedFile() throws Exception {
        backUp();
        byte[] bytes = Files.readAllBytes(backup);
        bytes[bytes.length / 2] ^= 1;
        Files.write(backup, bytes);

        Finished restored = run("restore.sh", backup.toString(), RESTORED);

        assertThat(restored.exitCode()).isEqualTo(1);
        assertThat(restored.output()).contains("damaged");
        assertThat(PostgresTestcontainer.ownerJdbcClient().sql("SELECT count(*) FROM pg_database WHERE datname = ?")
                .param(RESTORED).query(Long.class).single()).isZero();
    }

    @Test
    void aBackupOrADatabaseIsNeverOverwritten() throws Exception {
        backUp();
        byte[] first = Files.readAllBytes(backup);
        assertThat(run("backup.sh", backup.toString())).returns(1, Finished::exitCode);
        assertThat(Files.readAllBytes(backup)).isEqualTo(first);

        Finished restored = run("restore.sh", backup.toString(), "settle");

        assertThat(restored.exitCode()).isEqualTo(1);
        assertThat(restored.output()).contains("database settle exists already");
    }

    @Test
    void anUnreachableDatabaseLeavesNoBackupBehind() throws Exception {
        assertThat(run(Map.of("SETTLE_DB_NAME", "no_such_database"), "backup.sh", backup.toString()).exitCode()).isNotZero();

        assertThat(directory).isEmptyDirectory();
    }

    private void backUp() throws Exception {
        Finished finished = run("backup.sh", backup.toString());
        assertThat(finished.exitCode()).as(finished.output()).isZero();
    }

    private static Finished run(String script, String... arguments) throws Exception {
        return run(Map.of(), script, arguments);
    }

    private static Finished run(Map<String, String> settings, String script, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("bash", Path.of("..", "scripts", script).toString()));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("SETTLE_PG", "docker exec -i " + PostgresTestcontainer.containerId());
        // The checker itself is run by the test, inside this JVM.
        builder.environment().put("SETTLE_CHECK", "eval echo the books of \"$SETTLE_RESTORED\"");
        builder.environment().putAll(settings);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Finished(process.waitFor(), output);
    }

    /** For each table the number of rows and a checksum over all of them. */
    private static Map<String, String> contents(JdbcClient jdbc) {
        Map<String, String> tables = new TreeMap<>();
        jdbc.sql("SELECT tablename FROM pg_tables WHERE schemaname = 'settle'").query(String.class).list()
                .forEach(table -> tables.put(table, jdbc.sql("SELECT count(*) || ' ' || coalesce(md5(string_agg(t::text, '|' ORDER BY t::text)), '') FROM "
                        + table + " t").query(String.class).single()));
        return tables;
    }

    private static JdbcClient as(String user, String password) {
        return JdbcClient.create(new DriverManagerDataSource(PostgresTestcontainer.jdbcUrl(RESTORED), user, password));
    }
}
