package io.github.datallmhub.agentflow4j.checkpoint;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A run across real processes, on PostgreSQL: each step is a separate JVM
 * that exits, or is killed, before the next one starts. Skipped where Docker
 * is not available.
 */
class ProcessRestartTests {

    private static PostgreSQLContainer postgres;

    private JdbcTemplate jdbc;

    @BeforeAll
    static void startPostgres() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
        postgres = new PostgreSQLContainer("postgres:16-alpine");
        postgres.start();
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void freshTables() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("DROP TABLE IF EXISTS " + RestartProbe.TABLE);
        jdbc.execute("DROP TABLE IF EXISTS " + RestartProbe.EFFECTS);
        jdbc.execute("CREATE TABLE " + RestartProbe.EFFECTS + " (run_id VARCHAR(128) NOT NULL)");
        new JdbcCheckpointStore(jdbc, new DataSourceTransactionManager(ds),
                new JacksonCheckpointCodec(new StateTypeRegistry()), RestartProbe.TABLE).createTableIfMissing();
    }

    @Test
    void aRunPausedByOneProcessIsResumedByAnother() throws Exception {
        assertThat(runToTheEnd("gated-start")).contains("PAUSED approval.required:charge");
        assertThat(effects()).isZero();

        assertThat(runToTheEnd("gated-approve")).contains("DONE charged");

        assertThat(effects()).isEqualTo(1);
        assertThat(checkpoints()).isZero();
    }

    @Test
    void aRunWhoseProcessIsKilledMidNodeIsInDoubtAndRunsAgainOnlyWhenTakenOver() throws Exception {
        Process first = start("start-and-hang");
        try (BufferedReader out = new BufferedReader(
                new InputStreamReader(first.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            do {
                line = out.readLine();
            }
            while (line != null && !line.equals("CHARGING"));
            assertThat(line).as("the first process reached the node").isEqualTo("CHARGING");
        }
        finally {
            first.destroyForcibly();
            first.waitFor(30, TimeUnit.SECONDS);
        }
        assertThat(effects()).isEqualTo(1);

        assertThat(runToTheEnd("resume")).contains("IN_DOUBT [charge]");
        assertThat(effects()).as("an ordinary resume does not repeat the charge").isEqualTo(1);

        assertThat(runToTheEnd("take-over")).contains("DONE charged");
        assertThat(effects()).isEqualTo(2);
        assertThat(checkpoints()).isZero();
    }

    private int effects() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + RestartProbe.EFFECTS, Integer.class);
    }

    private int checkpoints() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + RestartProbe.TABLE, Integer.class);
    }

    private static Process start(String step) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(RestartProbe.class.getName());
        command.add(step);
        command.add(postgres.getJdbcUrl());
        command.add(postgres.getUsername());
        command.add(postgres.getPassword());
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    private static String runToTheEnd(String step) throws Exception {
        Process process = start(step);
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
        return output;
    }
}
