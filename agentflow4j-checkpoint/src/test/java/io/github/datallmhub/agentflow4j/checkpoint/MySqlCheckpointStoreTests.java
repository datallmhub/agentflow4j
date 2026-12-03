package io.github.datallmhub.agentflow4j.checkpoint;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mysql.MySQLContainer;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** {@link JdbcCheckpointStoreContract} on MySQL. Skipped where Docker is not available. */
class MySqlCheckpointStoreTests extends JdbcCheckpointStoreContract {

    private static MySQLContainer mysql;

    @BeforeAll
    static void startMySql() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
        mysql = new MySQLContainer("mysql:8.4");
        mysql.start();
    }

    @AfterAll
    static void stopMySql() {
        if (mysql != null) {
            mysql.stop();
        }
    }

    @Override
    String jdbcUrl() {
        return mysql.getJdbcUrl();
    }

    @Override
    String username() {
        return mysql.getUsername();
    }

    @Override
    String password() {
        return mysql.getPassword();
    }
}
