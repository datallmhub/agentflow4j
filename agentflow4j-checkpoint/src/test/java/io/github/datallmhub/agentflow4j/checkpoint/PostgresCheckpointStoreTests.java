package io.github.datallmhub.agentflow4j.checkpoint;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** {@link JdbcCheckpointStoreContract} on PostgreSQL. Skipped where Docker is not available. */
class PostgresCheckpointStoreTests extends JdbcCheckpointStoreContract {

    private static PostgreSQLContainer postgres;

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

    @Override
    String jdbcUrl() {
        return postgres.getJdbcUrl();
    }

    @Override
    String username() {
        return postgres.getUsername();
    }

    @Override
    String password() {
        return postgres.getPassword();
    }
}
