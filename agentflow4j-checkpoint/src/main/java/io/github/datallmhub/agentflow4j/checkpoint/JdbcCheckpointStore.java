package io.github.datallmhub.agentflow4j.checkpoint;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

import io.github.datallmhub.agentflow4j.graph.Checkpoint;
import io.github.datallmhub.agentflow4j.graph.CheckpointConflictException;
import io.github.datallmhub.agentflow4j.graph.CheckpointStore;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcCheckpointStore implements CheckpointStore {

    public static final String DEFAULT_TABLE = "agent_checkpoint";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final CheckpointCodec codec;
    private final String table;
    // Whether the table has the revision column: tables created before 1.2 do not.
    @Nullable
    private volatile Boolean revisionColumn;

    public JdbcCheckpointStore(JdbcTemplate jdbc, PlatformTransactionManager txManager, CheckpointCodec codec) {
        this(jdbc, txManager, codec, DEFAULT_TABLE);
    }

    public JdbcCheckpointStore(JdbcTemplate jdbc, PlatformTransactionManager txManager,
                               CheckpointCodec codec, String table) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.table = Objects.requireNonNull(table, "table");
        if (!table.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("Illegal table name: " + table);
        }
        DefaultTransactionDefinition def = new DefaultTransactionDefinition();
        def.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"), def);
    }

    public void createTableIfMissing() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + table + " ("
                + "run_id VARCHAR(128) PRIMARY KEY,"
                + "payload " + payloadColumnType(databaseProductName()) + " NOT NULL,"
                + "checkpoint_version INT NOT NULL,"
                + "revision BIGINT DEFAULT 0 NOT NULL,"
                + "created_at TIMESTAMP NOT NULL,"
                + "updated_at TIMESTAMP NOT NULL)");
        revisionColumn = null;
    }

    /**
     * Asked from the driver's metadata, not by running a statement that fails:
     * a failed statement would abort a transaction the caller has open.
     */
    private boolean hasRevisionColumn() {
        Boolean known = revisionColumn;
        if (known == null) {
            known = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection -> {
                java.sql.DatabaseMetaData metaData = connection.getMetaData();
                // Unquoted identifiers are stored upper case by some databases, lower case by others.
                for (String name : List.of(table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT))) {
                    for (String column : List.of("revision", "REVISION")) {
                        try (java.sql.ResultSet columns =
                                     metaData.getColumns(connection.getCatalog(), null, name, column)) {
                            if (columns.next()) {
                                return true;
                            }
                        }
                    }
                }
                return false;
            }));
            revisionColumn = known;
        }
        return known;
    }

    @Nullable
    private String databaseProductName() {
        return jdbc.execute((ConnectionCallback<String>) connection ->
                connection.getMetaData().getDatabaseProductName());
    }

    /**
     * {@code CLOB} is the standard type, but PostgreSQL and MySQL do not have
     * it, and MySQL's {@code TEXT} stops at 64 KB, which a long conversation
     * exceeds.
     */
    static String payloadColumnType(@Nullable String databaseProductName) {
        String product = databaseProductName == null ? "" : databaseProductName.toLowerCase(Locale.ROOT);
        if (product.contains("postgresql")) {
            return "TEXT";
        }
        if (product.contains("mysql") || product.contains("mariadb")) {
            return "LONGTEXT";
        }
        return "CLOB";
    }

    @Override
    public void save(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        String payload = codec.encode(checkpoint);
        try {
            write(checkpoint, payload);
        }
        catch (DataIntegrityViolationException raced) {
            // Another writer inserted the first row of this run between our UPDATE
            // and our INSERT: the row is there now, so the UPDATE finds it.
            write(checkpoint, payload);
        }
    }

    private void write(Checkpoint checkpoint, String payload) {
        Timestamp now = Timestamp.from(Instant.now());
        boolean withRevision = hasRevisionColumn();
        tx.executeWithoutResult(status -> {
            try {
                int updated = withRevision
                        ? jdbc.update("UPDATE " + table
                                + " SET payload=?, checkpoint_version=?, revision=?, updated_at=? WHERE run_id=?",
                                payload, CheckpointDto.CURRENT_VERSION, checkpoint.revision(), now,
                                checkpoint.runId())
                        : jdbc.update("UPDATE " + table
                                + " SET payload=?, checkpoint_version=?, updated_at=? WHERE run_id=?",
                                payload, CheckpointDto.CURRENT_VERSION, now, checkpoint.runId());
                if (updated == 0) {
                    insert(checkpoint, payload, now, withRevision);
                }
            } catch (DataAccessException ex) {
                status.setRollbackOnly();
                throw ex;
            }
        });
    }

    private void insert(Checkpoint checkpoint, String payload, Timestamp now, boolean withRevision) {
        if (withRevision) {
            jdbc.update("INSERT INTO " + table
                    + " (run_id, payload, checkpoint_version, revision, created_at, updated_at)"
                    + " VALUES (?,?,?,?,?,?)",
                    checkpoint.runId(), payload, CheckpointDto.CURRENT_VERSION, checkpoint.revision(), now, now);
        }
        else {
            jdbc.update("INSERT INTO " + table
                    + " (run_id, payload, checkpoint_version, created_at, updated_at) VALUES (?,?,?,?,?)",
                    checkpoint.runId(), payload, CheckpointDto.CURRENT_VERSION, now, now);
        }
    }

    /**
     * Atomic: one statement updates the row only where it still holds the
     * revision the caller read, so of several callers one gets through. It needs the
     * {@code revision} column, which {@link #createTableIfMissing()} creates
     * since 1.2. On a table created earlier, add it with
     * {@code ALTER TABLE agent_checkpoint ADD COLUMN revision BIGINT DEFAULT 0 NOT NULL}.
     */
    @Override
    public Checkpoint saveIfUnchanged(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        if (!hasRevisionColumn()) {
            throw new IllegalStateException("Table " + table + " has no 'revision' column, which a"
                    + " conditional save needs. Add it with: ALTER TABLE " + table
                    + " ADD COLUMN revision BIGINT DEFAULT 0 NOT NULL");
        }
        Checkpoint next = checkpoint.withRevision(checkpoint.revision() + 1);
        String payload = codec.encode(next);
        Timestamp now = Timestamp.from(Instant.now());
        int updated = jdbc.update("UPDATE " + table
                + " SET payload=?, checkpoint_version=?, revision=?, updated_at=?"
                + " WHERE run_id=? AND revision=?",
                payload, CheckpointDto.CURRENT_VERSION, next.revision(), now,
                checkpoint.runId(), checkpoint.revision());
        if (updated != 1) {
            throw new CheckpointConflictException(checkpoint.runId(), checkpoint.revision());
        }
        return next;
    }

    @Override
    public Optional<Checkpoint> load(String runId) {
        Objects.requireNonNull(runId, "runId");
        List<String> rows = jdbc.query(
                "SELECT payload FROM " + table + " WHERE run_id = ?",
                (rs, i) -> rs.getString(1),
                runId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(codec.decode(rows.get(0)));
    }

    @Override
    public void delete(String runId) {
        Objects.requireNonNull(runId, "runId");
        jdbc.update("DELETE FROM " + table + " WHERE run_id = ?", runId);
    }
}
