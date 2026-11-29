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

import javax.sql.DataSource;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.graph.AgentGraph;
import io.github.datallmhub.agentflow4j.graph.ApprovalGate;
import io.github.datallmhub.agentflow4j.graph.CheckpointStore;
import io.github.datallmhub.agentflow4j.graph.ResumeOptions;
import io.github.datallmhub.agentflow4j.graph.RunInDoubtException;
import io.github.datallmhub.agentflow4j.graph.RunOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code exclusiveResume} over the JDBC store: each caller builds its own
 * graph, as separate instances of an application would, and only the table is
 * shared.
 */
class ExclusiveResumeJdbcTests {

    private static final String GATED = "payment.transfer";

    private DriverManagerDataSource ds;
    private JdbcTemplate jdbc;
    private JdbcCheckpointStore store;

    @BeforeEach
    void setUp() {
        ds = new DriverManagerDataSource(
                "jdbc:h2:mem:exclusive-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        ds.setDriverClassName("org.h2.Driver");
        jdbc = new JdbcTemplate(ds);
        store = new JdbcCheckpointStore(jdbc, new DataSourceTransactionManager(ds),
                new JacksonCheckpointCodec(new StateTypeRegistry()));
        store.createTableIfMissing();
    }

    @AfterEach
    void tearDown() throws Exception {
        jdbc.execute("DROP ALL OBJECTS");
        ((DataSource) ds).getConnection().close();
    }

    private static AgentGraph graph(CheckpointStore store, AtomicInteger transfers) {
        return AgentGraph.builder()
                .addNode(GATED, ctx -> {
                    transfers.incrementAndGet();
                    return AgentResult.ofText("transferred");
                })
                .approvalGate(ApprovalGate.requireFor(GATED))
                .checkpointStore(store)
                .exclusiveResume(true)
                .build();
    }

    @Test
    void ofSeveralInstancesResumingTheSameRunOneRunsTheNode() throws Exception {
        int instances = 6;
        ExecutorService pool = Executors.newFixedThreadPool(instances);
        try {
            for (int round = 0; round < 15; round++) {
                String runId = "run-" + round;
                AtomicInteger transfers = new AtomicInteger();
                graph(store, transfers).invoke(AgentContext.of("pay"), RunOptions.ofRunId(runId));

                CountDownLatch start = new CountDownLatch(1);
                List<Future<AgentResult>> resumes = new ArrayList<>();
                for (int i = 0; i < instances; i++) {
                    AgentGraph instance = graph(store, transfers);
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
                        assertThat(resume.get(10, TimeUnit.SECONDS).text()).isEqualTo("transferred");
                        completed++;
                    }
                    catch (ExecutionException refused) {
                        assertThat(refused.getCause()).isInstanceOf(RuntimeException.class);
                    }
                }
                assertThat(completed).isEqualTo(1);
                assertThat(transfers).hasValue(1);
                assertThat(store.load(runId)).isEmpty();
            }
        }
        finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aRunLeftExecutingInTheTableIsInDoubtForAnotherInstance() {
        AtomicInteger attempts = new AtomicInteger();
        AgentGraph crashing = AgentGraph.builder()
                .addNode("charge", ctx -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("connection lost after the request was sent");
                })
                .checkpointStore(store)
                .exclusiveResume(true)
                .build();
        crashing.invoke(AgentContext.of("pay"), RunOptions.ofRunId("run-x"));

        AgentGraph other = AgentGraph.builder()
                .addNode("charge", ctx -> {
                    attempts.incrementAndGet();
                    return AgentResult.ofText("charged");
                })
                .checkpointStore(store)
                .exclusiveResume(true)
                .build();

        assertThatThrownBy(() -> other.resume("run-x")).isInstanceOf(RunInDoubtException.class);
        assertThat(attempts).hasValue(1);
        assertThat(other.resume("run-x", ResumeOptions.none().takingOver()).text()).isEqualTo("charged");
        assertThat(attempts).hasValue(2);
    }
}
