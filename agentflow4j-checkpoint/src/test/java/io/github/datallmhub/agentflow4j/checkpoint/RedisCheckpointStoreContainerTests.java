package io.github.datallmhub.agentflow4j.checkpoint;

import java.time.Duration;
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
import io.github.datallmhub.agentflow4j.graph.AgentGraph;
import io.github.datallmhub.agentflow4j.graph.ApprovalGate;
import io.github.datallmhub.agentflow4j.graph.Checkpoint;
import io.github.datallmhub.agentflow4j.graph.CheckpointConflictException;
import io.github.datallmhub.agentflow4j.graph.ResumeOptions;
import io.github.datallmhub.agentflow4j.graph.RunOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** {@link RedisCheckpointStore} on a real Redis server. Skipped where Docker is not available. */
class RedisCheckpointStoreContainerTests {

    private static final String GATED = "payment.transfer";
    private static final AtomicInteger PREFIXES = new AtomicInteger();

    private static GenericContainer<?> redis;
    private static LettuceConnectionFactory connections;
    private static StringRedisTemplate template;

    private final String prefix = "test:" + PREFIXES.incrementAndGet() + ":";
    private final JacksonCheckpointCodec codec = new JacksonCheckpointCodec(new StateTypeRegistry());

    @BeforeAll
    static void startRedis() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
        redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
        redis.start();
        connections = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        connections.afterPropertiesSet();
        template = new StringRedisTemplate(connections);
    }

    @AfterAll
    static void stopRedis() {
        if (connections != null) {
            connections.destroy();
        }
        if (redis != null) {
            redis.stop();
        }
    }

    private RedisCheckpointStore store() {
        return new RedisCheckpointStore(template, codec, prefix, null);
    }

    @Test
    void savesLoadsAndDeletes() {
        RedisCheckpointStore store = store();
        Checkpoint cp = new Checkpoint("run-a", "plan", AgentContext.of("go"), 2, null);

        store.save(cp);

        assertThat(store.load("run-a").orElseThrow().iterations()).isEqualTo(2);
        store.delete("run-a");
        assertThat(store.load("run-a")).isEmpty();
    }

    @Test
    void aCheckpointExpiresAfterItsTimeToLive() throws Exception {
        RedisCheckpointStore store = new RedisCheckpointStore(template, codec, prefix, Duration.ofMillis(300));
        Checkpoint cp = new Checkpoint("run-ttl", "plan", AgentContext.empty(), 0, null);
        store.save(cp);
        Checkpoint kept = store.saveIfUnchanged(cp);

        assertThat(template.getExpire(prefix + "run-ttl", TimeUnit.MILLISECONDS)).isBetween(1L, 300L);
        assertThat(kept.revision()).isEqualTo(1);
        Thread.sleep(600);
        assertThat(store.load("run-ttl")).isEmpty();
    }

    @Test
    void aConditionalSaveOnAMissingOrMovedCheckpointIsAConflict() {
        RedisCheckpointStore store = store();
        Checkpoint read = new Checkpoint("run-c", "plan", AgentContext.empty(), 0, null);

        assertThatThrownBy(() -> store.saveIfUnchanged(read)).isInstanceOf(CheckpointConflictException.class);
        store.save(read);
        Checkpoint saved = store.saveIfUnchanged(read);

        assertThatThrownBy(() -> store.saveIfUnchanged(read)).isInstanceOf(CheckpointConflictException.class);
        assertThat(store.saveIfUnchanged(saved).revision()).isEqualTo(2);
        assertThat(store.load("run-c").orElseThrow().revision()).isEqualTo(2);
    }

    @Test
    void aPayloadWrittenBeforeRevisionsExistedCountsAsRevisionZero() {
        template.opsForValue().set(prefix + "run-old", "{\"version\":3,\"runId\":\"run-old\",\"nextNode\":\"plan\","
                + "\"nextNodes\":[\"plan\"],\"iterations\":0,\"completedNodes\":[],\"messages\":[],\"state\":[]}");
        RedisCheckpointStore store = store();

        Checkpoint read = store.load("run-old").orElseThrow();

        assertThat(read.revision()).isZero();
        assertThat(store.saveIfUnchanged(read).revision()).isEqualTo(1);
    }

    @Test
    void ofSeveralCallersSavingFromTheSameRevisionOneGetsThrough() throws Exception {
        RedisCheckpointStore store = store();
        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            for (int round = 0; round < 20; round++) {
                String runId = "run-race-" + round;
                Checkpoint read = new Checkpoint(runId, "plan", AgentContext.empty(), 0, null);
                store.save(read);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> saves = new ArrayList<>();
                for (int i = 0; i < callers; i++) {
                    saves.add(pool.submit(() -> {
                        start.await();
                        try {
                            store.saveIfUnchanged(read);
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
    void ofSeveralInstancesResumingTheSameRunOneRunsTheNode() throws Exception {
        int instances = 6;
        ExecutorService pool = Executors.newFixedThreadPool(instances);
        try {
            for (int round = 0; round < 10; round++) {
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
