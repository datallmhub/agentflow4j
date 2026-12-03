package io.github.datallmhub.agentflow4j.graph;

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
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * With {@code exclusiveResume}, a run is continued by one caller at a time,
 * and a run that stopped while it was executing waits for a decision instead
 * of being rerun.
 */
class AgentGraphExclusiveResumeTests {

    private static final String GATED = "payment.transfer";

    @Test
    void aSecondResumeWhileTheFirstIsRunningIsRefused() throws Exception {
        AtomicInteger transfers = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        AgentGraph graph = AgentGraph.builder()
                .addNode(GATED, ctx -> {
                    transfers.incrementAndGet();
                    entered.countDown();
                    await(finish);
                    return AgentResult.ofText("transferred");
                })
                .approvalGate(ApprovalGate.requireFor(GATED))
                .checkpointStore(store)
                .exclusiveResume(true)
                .build();
        graph.invoke(AgentContext.of("pay"), RunOptions.ofRunId("run-1"));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<AgentResult> first = pool.submit(() -> graph.resume("run-1", ResumeOptions.ofApproval(GATED)));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> graph.resume("run-1", ResumeOptions.ofApproval(GATED)))
                    .isInstanceOfSatisfying(RunInDoubtException.class,
                            inDoubt -> assertThat(inDoubt.nodes()).containsExactly(GATED));

            finish.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).text()).isEqualTo("transferred");
        }
        finally {
            finish.countDown();
            pool.shutdownNow();
        }
        assertThat(transfers).hasValue(1);
        assertThat(store.load("run-1")).isEmpty();
    }

    @Test
    void ofSeveralSimultaneousResumesOneRunsTheNode() throws Exception {
        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            for (int round = 0; round < 25; round++) {
                AtomicInteger transfers = new AtomicInteger();
                AgentGraph graph = AgentGraph.builder()
                        .addNode(GATED, ctx -> {
                            transfers.incrementAndGet();
                            return AgentResult.ofText("transferred");
                        })
                        .approvalGate(ApprovalGate.requireFor(GATED))
                        .checkpointStore(new InMemoryCheckpointStore())
                        .exclusiveResume(true)
                        .build();
                graph.invoke(AgentContext.of("pay"), RunOptions.ofRunId("run-2"));

                CountDownLatch start = new CountDownLatch(1);
                List<Future<AgentResult>> resumes = new ArrayList<>();
                for (int i = 0; i < callers; i++) {
                    Callable<AgentResult> resume = () -> {
                        start.await();
                        return graph.resume("run-2", ResumeOptions.ofApproval(GATED));
                    };
                    resumes.add(pool.submit(resume));
                }
                start.countDown();

                int completed = 0;
                for (Future<AgentResult> resume : resumes) {
                    try {
                        assertThat(resume.get(5, TimeUnit.SECONDS).text()).isEqualTo("transferred");
                        completed++;
                    }
                    catch (ExecutionException refused) {
                        // The run was claimed, then finished, by the caller that got through.
                        assertThat(refused.getCause()).isInstanceOfAny(CheckpointConflictException.class,
                                RunInDoubtException.class, IllegalStateException.class);
                    }
                }
                assertThat(completed).isEqualTo(1);
                assertThat(transfers).hasValue(1);
            }
        }
        finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aRunThatStoppedMidNodeIsInDoubtUntilTakenOver() {
        AtomicInteger attempts = new AtomicInteger();
        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        AgentGraph graph = AgentGraph.builder()
                .addNode("charge", ctx -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new IllegalStateException("connection lost after the request was sent");
                    }
                    return AgentResult.ofText("charged");
                })
                .checkpointStore(store)
                .exclusiveResume(true)
                .build();

        AgentResult failed = graph.invoke(AgentContext.of("pay"), RunOptions.ofRunId("run-3"));
        assertThat(failed.hasError()).isTrue();

        assertThatThrownBy(() -> graph.resume("run-3"))
                .isInstanceOfSatisfying(RunInDoubtException.class, inDoubt -> {
                    assertThat(inDoubt.runId()).isEqualTo("run-3");
                    assertThat(inDoubt.nodes()).containsExactly("charge");
                });
        assertThat(attempts).hasValue(1);

        AgentResult rerun = graph.resume("run-3", ResumeOptions.none().takingOver());
        assertThat(rerun.text()).isEqualTo("charged");
        assertThat(attempts).hasValue(2);
        assertThat(store.load("run-3")).isEmpty();
    }

    @Test
    void aCallerThatLostTheRunStopsBeforeTheNextNode() throws Exception {
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger secondCalls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AgentGraph graph = AgentGraph.builder()
                .addNode("first", ctx -> {
                    if (firstCalls.incrementAndGet() == 1) {
                        entered.countDown();
                        await(finish);
                    }
                    return AgentResult.ofText("first");
                })
                .addNode("second", ctx -> {
                    secondCalls.incrementAndGet();
                    return AgentResult.ofText("second");
                })
                .addEdge("first", "second")
                .checkpointStore(new InMemoryCheckpointStore())
                .exclusiveResume(true)
                .build();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<AgentResult> stalled = pool.submit(
                    () -> graph.invoke(AgentContext.of("go"), RunOptions.ofRunId("run-4")));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            // An operator decides the first caller is gone and takes the run over.
            AgentResult takenOver = graph.resume("run-4", ResumeOptions.none().takingOver());
            assertThat(takenOver.text()).isEqualTo("second");

            finish.countDown();
            AgentResult late = stalled.get(5, TimeUnit.SECONDS);
            assertThat(late.hasError()).isTrue();
            assertThat(late.error().cause()).isInstanceOf(CheckpointConflictException.class);
        }
        finally {
            finish.countDown();
            pool.shutdownNow();
        }
        assertThat(secondCalls).hasValue(1);
    }

    @Test
    void startingARunUnderAnIdThatIsAlreadyCheckpointedIsRefused() {
        AgentGraph graph = AgentGraph.builder()
                .addNode(GATED, ctx -> AgentResult.ofText("transferred"))
                .approvalGate(ApprovalGate.requireFor(GATED))
                .checkpointStore(new InMemoryCheckpointStore())
                .exclusiveResume(true)
                .build();
        graph.invoke(AgentContext.of("pay"), RunOptions.ofRunId("run-5"));

        assertThatThrownBy(() -> graph.invoke(AgentContext.of("pay"), RunOptions.ofRunId("run-5")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already has a checkpoint");
    }

    @Test
    void withoutExclusiveResumeARunThatStoppedMidNodeIsRerun() {
        AtomicInteger attempts = new AtomicInteger();
        AgentGraph graph = AgentGraph.builder()
                .addNode("charge", ctx -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new IllegalStateException("connection lost");
                    }
                    return AgentResult.ofText("charged");
                })
                .checkpointStore(new InMemoryCheckpointStore())
                .build();
        graph.invoke(AgentContext.of("pay"), RunOptions.ofRunId("run-6"));

        assertThat(graph.resume("run-6").text()).isEqualTo("charged");
        assertThat(attempts).hasValue(2);
    }

    @Test
    void exclusiveResumeNeedsACheckpointStore() {
        assertThatThrownBy(() -> AgentGraph.builder()
                .addNode("a", ctx -> AgentResult.ofText("a"))
                .exclusiveResume(true)
                .build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CheckpointStore");
    }

    @Test
    void theInMemoryStoreRefusesASaveFromAStaleRevision() {
        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        Checkpoint read = new Checkpoint("run-7", "a", AgentContext.of("go"), 0, null);
        assertThatThrownBy(() -> store.saveIfUnchanged(read)).isInstanceOf(CheckpointConflictException.class);
        store.save(read);

        Checkpoint saved = store.saveIfUnchanged(read);

        assertThat(saved.revision()).isEqualTo(1);
        assertThatThrownBy(() -> store.saveIfUnchanged(read))
                .isInstanceOfSatisfying(CheckpointConflictException.class, conflict -> {
                    assertThat(conflict.runId()).isEqualTo("run-7");
                    assertThat(conflict.expectedRevision()).isZero();
                });
        assertThat(store.saveIfUnchanged(saved).revision()).isEqualTo(2);
    }

    @Test
    void aStoreWithoutAnAtomicSaveStillRefusesAStaleRevision() {
        java.util.Map<String, Checkpoint> rows = new java.util.concurrent.ConcurrentHashMap<>();
        CheckpointStore plain = new CheckpointStore() {
            @Override
            public void save(Checkpoint checkpoint) {
                rows.put(checkpoint.runId(), checkpoint);
            }

            @Override
            public java.util.Optional<Checkpoint> load(String runId) {
                return java.util.Optional.ofNullable(rows.get(runId));
            }

            @Override
            public void delete(String runId) {
                rows.remove(runId);
            }
        };
        Checkpoint read = new Checkpoint("run-8", "a", AgentContext.of("go"), 0, null);
        assertThatThrownBy(() -> plain.saveIfUnchanged(read)).isInstanceOf(CheckpointConflictException.class);
        plain.save(read);

        Checkpoint saved = plain.saveIfUnchanged(read);

        assertThat(saved.revision()).isEqualTo(1);
        assertThatThrownBy(() -> plain.saveIfUnchanged(read)).isInstanceOf(CheckpointConflictException.class);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
