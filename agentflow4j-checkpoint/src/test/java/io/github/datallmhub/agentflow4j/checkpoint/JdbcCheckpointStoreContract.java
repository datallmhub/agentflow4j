package io.github.datallmhub.agentflow4j.checkpoint;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.StateKey;
import io.github.datallmhub.agentflow4j.graph.AgentGraph;
import io.github.datallmhub.agentflow4j.graph.ApprovalGate;
import io.github.datallmhub.agentflow4j.graph.Checkpoint;
import io.github.datallmhub.agentflow4j.graph.CheckpointConflictException;
import io.github.datallmhub.agentflow4j.graph.ResumeOptions;
import io.github.datallmhub.agentflow4j.graph.RunOptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What {@link JdbcCheckpointStore} has to do on a real database. A subclass
 * starts one in a container and hands over the way to reach it; each test
 * works in a table of its own.
 */
abstract class JdbcCheckpointStoreContract {

    private static final String GATED = "payment.transfer";
    private static final StateKey<String> NOTE = StateKey.of("note", String.class);
    private static final AtomicInteger TABLES = new AtomicInteger();

    abstract String jdbcUrl();

    abstract String username();

    abstract String password();

    private final String table = "cp_" + TABLES.incrementAndGet() + "_" + Long.toString(System.nanoTime(), 36);

    /** A data source of its own each time, as a separate instance of the application would have. */
    private DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(jdbcUrl(), username(), password());
    }

    private JdbcCheckpointStore store() {
        DriverManagerDataSource ds = dataSource();
        return new JdbcCheckpointStore(new JdbcTemplate(ds), new DataSourceTransactionManager(ds),
                new JacksonCheckpointCodec(new StateTypeRegistry().register(NOTE)), table);
    }

    private JdbcCheckpointStore newTable() {
        JdbcCheckpointStore store = store();
        store.createTableIfMissing();
        return store;
    }

    @Test
    void theTableItCreatesHoldsALargeCheckpoint() {
        JdbcCheckpointStore store = newTable();
        store.createTableIfMissing();
        String large = "x".repeat(200_000);
        Checkpoint cp = new Checkpoint("run-big", "plan", AgentContext.of("go").with(NOTE, large), 3, null);

        store.save(cp);
        store.save(cp);

        Checkpoint loaded = store().load("run-big").orElseThrow();
        assertThat(loaded.context().get(NOTE)).isEqualTo(large);
        assertThat(loaded.iterations()).isEqualTo(3);
        store.delete("run-big");
        assertThat(store.load("run-big")).isEmpty();
    }

    @Test
    void ofSeveralCallersSavingFromTheSameRevisionOneGetsThrough() throws Exception {
        JdbcCheckpointStore store = newTable();
        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            for (int round = 0; round < 10; round++) {
                String runId = "run-race-" + round;
                Checkpoint read = new Checkpoint(runId, "plan", AgentContext.empty(), 0, null);
                store.save(read);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> saves = new ArrayList<>();
                for (int i = 0; i < callers; i++) {
                    JdbcCheckpointStore own = store();
                    saves.add(pool.submit(() -> {
                        start.await();
                        try {
                            own.saveIfUnchanged(read);
                            return true;
                        }
                        catch (CheckpointConflictException conflict) {
                            return false;
                        }
                    }));
                }
                start.countDown();
                int through = 0;
                for (Future<Boolean> save : saves) {
                    if (save.get(30, TimeUnit.SECONDS)) {
                        through++;
                    }
                }
                assertThat(through).isEqualTo(1);
                assertThat(store.load(runId).orElseThrow().revision()).isEqualTo(1);
            }
        }
        finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aConditionalSaveOnAMissingOrMovedCheckpointIsAConflict() {
        JdbcCheckpointStore store = newTable();
        Checkpoint read = new Checkpoint("run-c", "plan", AgentContext.empty(), 0, null);

        assertThatThrownBy(() -> store.saveIfUnchanged(read)).isInstanceOf(CheckpointConflictException.class);
        store.save(read);
        Checkpoint saved = store.saveIfUnchanged(read);

        assertThatThrownBy(() -> store.saveIfUnchanged(read)).isInstanceOf(CheckpointConflictException.class);
        assertThat(store.saveIfUnchanged(saved).revision()).isEqualTo(2);
    }

    @Test
    void concurrentFirstSavesOfARunAllSucceed() throws Exception {
        JdbcCheckpointStore store = newTable();
        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            for (int round = 0; round < 10; round++) {
                Checkpoint cp = new Checkpoint("run-first-" + round, "plan", AgentContext.empty(), 0, null);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> saves = new ArrayList<>();
                for (int i = 0; i < callers; i++) {
                    JdbcCheckpointStore own = store();
                    saves.add(pool.submit(() -> {
                        start.await();
                        own.save(cp);
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> save : saves) {
                    save.get(30, TimeUnit.SECONDS);
                }
                assertThat(store.load(cp.runId())).isPresent();
            }
        }
        finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aTableCreatedBefore12GainsTheRevisionColumnWithTheDocumentedStatement() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource());
        String payloadType = JdbcCheckpointStore.payloadColumnType(jdbc.execute(
                (org.springframework.jdbc.core.ConnectionCallback<String>) c -> c.getMetaData().getDatabaseProductName()));
        jdbc.execute("CREATE TABLE " + table + " (run_id VARCHAR(128) PRIMARY KEY, payload " + payloadType
                + " NOT NULL, checkpoint_version INT NOT NULL, created_at TIMESTAMP NOT NULL,"
                + " updated_at TIMESTAMP NOT NULL)");
        Checkpoint cp = new Checkpoint("run-l", "plan", AgentContext.empty(), 0, null);
        JdbcCheckpointStore before = store();

        before.save(cp);
        assertThatThrownBy(() -> before.saveIfUnchanged(cp)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ALTER TABLE " + table + " ADD COLUMN revision BIGINT DEFAULT 0 NOT NULL");

        jdbc.execute("ALTER TABLE " + table + " ADD COLUMN revision BIGINT DEFAULT 0 NOT NULL");

        JdbcCheckpointStore after = store();
        assertThat(after.load("run-l")).isPresent();
        assertThat(after.saveIfUnchanged(cp).revision()).isEqualTo(1);
    }

    @Test
    void ofSeveralInstancesResumingTheSameRunOneRunsTheNode() throws Exception {
        newTable();
        int instances = 6;
        ExecutorService pool = Executors.newFixedThreadPool(instances);
        try {
            for (int round = 0; round < 5; round++) {
                String runId = "run-" + round;
                AtomicInteger transfers = new AtomicInteger();
                graph(transfers).invoke(AgentContext.of("pay"), RunOptions.ofRunId(runId));

                CountDownLatch start = new CountDownLatch(1);
                List<Future<AgentResult>> resumes = new ArrayList<>();
                for (int i = 0; i < instances; i++) {
                    AgentGraph instance = graph(transfers);
                    Callable<AgentResult> resume = () -> {
                        start.await();
                        return instance.resume(runId, ResumeOptions.ofApproval(GATED));
                    };
                    resumes.add(pool.submit(resume));
                }
                start.countDown();

                int completed = 0;
                for (Future<AgentResult> resume : resumes) {
                    try {
                        assertThat(resume.get(30, TimeUnit.SECONDS).text()).isEqualTo("transferred");
                        completed++;
                    }
                    catch (ExecutionException refused) {
                        assertThat(refused.getCause()).isInstanceOf(RuntimeException.class);
                    }
                }
                assertThat(completed).isEqualTo(1);
                assertThat(transfers).hasValue(1);
                assertThat(store().load(runId)).isEmpty();
            }
        }
        finally {
            pool.shutdownNow();
        }
    }

    /** Its own store, data source and connections: only the table is shared between two graphs. */
    private AgentGraph graph(AtomicInteger transfers) {
        return AgentGraph.builder()
                .addNode(GATED, ctx -> {
                    transfers.incrementAndGet();
                    return AgentResult.ofText("transferred");
                })
                .approvalGate(ApprovalGate.requireFor(GATED))
                .checkpointStore(store())
                .exclusiveResume(true)
                .build();
    }
}
