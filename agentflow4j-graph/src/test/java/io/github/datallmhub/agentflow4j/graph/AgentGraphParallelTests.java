package io.github.datallmhub.agentflow4j.graph;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentEvent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.StateKey;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;

class AgentGraphParallelTests {

    private static final StateKey<String> LEFT = StateKey.of("left", String.class);
    private static final StateKey<String> RIGHT = StateKey.of("right", String.class);
    private static final StateKey<String> SHARED = StateKey.of("shared", String.class);

    @Test
    void branchesOfAFanOutRunAtTheSameTime() throws Exception {
        CountDownLatch bothEntered = new CountDownLatch(2);
        Agent branch = ctx -> {
            bothEntered.countDown();
            try {
                // Fails unless the other branch is running concurrently.
                assertThat(bothEntered.await(2, TimeUnit.SECONDS)).isTrue();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return AgentResult.ofText("done");
        };

        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("a", branch)
                .addNode("b", branch)
                .addEdge("fork", "a")
                .addEdge("fork", "b")
                .build();

        graph.invoke(AgentContext.of("go"));

        assertThat(bothEntered.getCount()).isZero();
    }

    @Test
    void stateOfBothBranchesIsMergedAndTheJoinRunsOnce() {
        AtomicInteger joinCalls = new AtomicInteger();
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("a", ctx -> AgentResult.builder().stateUpdates(Map.of(LEFT, "L")).completed(true).build())
                .addNode("b", ctx -> AgentResult.builder().stateUpdates(Map.of(RIGHT, "R")).completed(true).build())
                .addNode("join", ctx -> {
                    joinCalls.incrementAndGet();
                    return AgentResult.ofText(ctx.get(LEFT) + "+" + ctx.get(RIGHT));
                })
                .addEdge("fork", "a")
                .addEdge("fork", "b")
                .addEdge("a", "join")
                .addEdge("b", "join")
                .build();

        AgentResult result = graph.invoke(AgentContext.of("go"));

        assertThat(result.text()).isEqualTo("L+R");
        assertThat(joinCalls.get()).isEqualTo(1);
    }

    @Test
    void conflictingWritesFailTheRun() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("a", ctx -> AgentResult.builder().stateUpdates(Map.of(SHARED, "from-a")).completed(true).build())
                .addNode("b", ctx -> AgentResult.builder().stateUpdates(Map.of(SHARED, "from-b")).completed(true).build())
                .addEdge("fork", "a")
                .addEdge("fork", "b")
                .build();

        AgentResult result = graph.invoke(AgentContext.of("go"));

        assertThat(result.hasError()).isTrue();
        assertThat(result.error().cause()).isInstanceOfSatisfying(StateConflictException.class, conflict -> {
            assertThat(conflict.key()).isEqualTo(SHARED);
            assertThat(List.of(conflict.firstNode(), conflict.secondNode())).containsExactlyInAnyOrder("a", "b");
        });
    }

    @Test
    void identicalWritesFromTwoBranchesAreNotAConflict() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("a", ctx -> AgentResult.builder().stateUpdates(Map.of(SHARED, "same")).completed(true).build())
                .addNode("b", ctx -> AgentResult.builder().stateUpdates(Map.of(SHARED, "same")).completed(true).build())
                .addNode("join", ctx -> AgentResult.ofText(ctx.get(SHARED)))
                .addEdge("fork", "a")
                .addEdge("fork", "b")
                .addEdge("a", "join")
                .addEdge("b", "join")
                .build();

        assertThat(graph.invoke(AgentContext.of("go")).text()).isEqualTo("same");
    }

    @Test
    void approvalPausesOnlyTheGatedBranch() {
        AtomicInteger gatedCalls = new AtomicInteger();
        List<String> ran = new CopyOnWriteArrayList<>();
        InMemoryCheckpointStore store = new InMemoryCheckpointStore();

        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("report", ctx -> {
                    ran.add("report");
                    return AgentResult.builder().stateUpdates(Map.of(LEFT, "report")).completed(true).build();
                })
                .addNode("payment.transfer", ctx -> {
                    gatedCalls.incrementAndGet();
                    ran.add("payment.transfer");
                    return AgentResult.ofText("transferred");
                })
                .addEdge("fork", "report")
                .addEdge("fork", "payment.transfer")
                .approvalGate(ApprovalGate.requireFor("payment.transfer"))
                .checkpointStore(store)
                .build();

        AgentResult paused = graph.invoke(AgentContext.of("go"), RunOptions.ofRunId("run-p"));

        assertThat(paused.isInterrupted()).isTrue();
        assertThat(ran).containsExactly("report");
        assertThat(gatedCalls.get()).isZero();
        assertThat(store.load("run-p")).isPresent();
        assertThat(store.load("run-p").get().nextNodes()).contains("payment.transfer");

        AgentResult resumed = graph.resume("run-p", ResumeOptions.ofApproval("payment.transfer"));

        assertThat(resumed.text()).isEqualTo("transferred");
        assertThat(gatedCalls.get()).isEqualTo(1);
        // The branch that already ran is not replayed.
        assertThat(ran).containsExactly("report", "payment.transfer");
    }

    @Test
    void aJoinWaitsForABranchHeldBackByApproval() {
        AtomicInteger joinCalls = new AtomicInteger();
        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("free", ctx -> AgentResult.builder().stateUpdates(Map.of(LEFT, "free")).completed(true).build())
                .addNode("paid", ctx -> AgentResult.builder().stateUpdates(Map.of(RIGHT, "paid")).completed(true).build())
                .addNode("join", ctx -> {
                    joinCalls.incrementAndGet();
                    return AgentResult.ofText(ctx.get(LEFT) + "+" + ctx.get(RIGHT));
                })
                .addEdge("fork", "free")
                .addEdge("fork", "paid")
                .addEdge("free", "join")
                .addEdge("paid", "join")
                .approvalGate(ApprovalGate.requireFor("paid"))
                .checkpointStore(store)
                .build();

        graph.invoke(AgentContext.of("go"), RunOptions.ofRunId("run-j"));
        assertThat(joinCalls.get()).as("the join must not run before the gated branch").isZero();

        AgentResult result = graph.resume("run-j", ResumeOptions.ofApproval("paid"));

        assertThat(joinCalls.get()).isEqualTo(1);
        assertThat(result.text()).isEqualTo("free+paid");
    }

    @Test
    void maxConcurrencyBoundsTheNumberOfBranchesInFlight() {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        Agent branch = ctx -> {
            int now = inFlight.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            try { Thread.sleep(30); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            inFlight.decrementAndGet();
            return AgentResult.ofText("ok");
        };

        AgentGraph.Builder builder = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .maxConcurrency(2);
        for (int i = 0; i < 6; i++) {
            builder.addNode("b" + i, branch).addEdge("fork", "b" + i);
        }

        builder.build().invoke(AgentContext.of("go"));

        assertThat(peak.get()).isLessThanOrEqualTo(2);
    }

    @Test
    void singleDirectEdgeStillRunsSequentially() {
        List<String> order = new CopyOnWriteArrayList<>();
        AgentGraph graph = AgentGraph.builder()
                .addNode("a", ctx -> { order.add("a"); return AgentResult.ofText("a"); })
                .addNode("b", ctx -> { order.add("b"); return AgentResult.ofText("b"); })
                .addEdge("a", "b")
                .build();

        assertThat(graph.invoke(AgentContext.empty()).text()).isEqualTo("b");
        assertThat(order).containsExactly("a", "b");
    }

    @Test
    void streamedBranchesRunAtTheSameTime() {
        CountDownLatch bothEntered = new CountDownLatch(2);
        Agent branch = ctx -> {
            bothEntered.countDown();
            try {
                assertThat(bothEntered.await(2, TimeUnit.SECONDS)).isTrue();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return AgentResult.ofText("done");
        };
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("a", branch)
                .addNode("b", branch)
                .addEdge("fork", "a")
                .addEdge("fork", "b")
                .build();

        AgentResult result = finalResult(graph.invokeStream(AgentContext.of("go")));

        assertThat(result.hasError()).isFalse();
        assertThat(bothEntered.getCount()).isZero();
    }

    @Test
    void maxConcurrencyBoundsTheStreamedBranchesInFlight() {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch twoEntered = new CountDownLatch(2);
        Agent branch = ctx -> {
            int now = inFlight.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            twoEntered.countDown();
            try {
                // The first two branches wait for each other, so both are in flight at once.
                twoEntered.await(2, TimeUnit.SECONDS);
                Thread.sleep(10);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            return AgentResult.ofText("ok");
        };
        AgentGraph.Builder builder = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .maxConcurrency(2);
        for (int i = 0; i < 6; i++) {
            builder.addNode("b" + i, branch).addEdge("fork", "b" + i);
        }

        finalResult(builder.build().invokeStream(AgentContext.of("go")));

        assertThat(peak.get()).isEqualTo(2);
    }

    @Test
    void eventsOfAStreamedWaveNameTheirNodeAndKeepTheirOrder() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", streaming("fork", "f"))
                .addNode("a", streaming("a", "a1", "a2", "a3"))
                .addNode("b", streaming("b", "b1", "b2", "b3"))
                .addNode("join", streaming("join", "j"))
                .addEdge("fork", "a")
                .addEdge("fork", "b")
                .addEdge("a", "join")
                .addEdge("b", "join")
                .build();

        List<AgentEvent> events = graph.invokeStream(AgentContext.of("go")).collectList().block();

        // A node running alone emits as before; the branches of the wave in between are scoped.
        assertThat(events).hasSize(13);
        assertThat(events.subList(0, 3)).containsExactly(
                AgentEvent.token("f"), AgentEvent.transition("fork", "a"), AgentEvent.transition("fork", "b"));
        List<AgentEvent> wave = events.subList(3, 9);
        assertThat(wave).allMatch(e -> e instanceof AgentEvent.Scoped);
        assertThat(tokensOf("a", wave)).containsExactly("a1", "a2", "a3");
        assertThat(tokensOf("b", wave)).containsExactly("b1", "b2", "b3");
        assertThat(events.subList(9, 12)).containsExactly(
                AgentEvent.transition("a", "join"), AgentEvent.transition("b", "join"), AgentEvent.token("j"));
        assertThat(events.get(12)).isInstanceOfSatisfying(AgentEvent.Completed.class,
                c -> assertThat(c.result().text()).isEqualTo("join"));
    }

    @Test
    void aStreamedRunCheckpointsOncePerWave() {
        List<List<String>> saved = new CopyOnWriteArrayList<>();
        AgentListener listener = new AgentListener() {
            @Override
            public void onCheckpoint(String graphName, Checkpoint checkpoint) {
                saved.add(checkpoint.nextNodes());
            }
        };
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("a", ctx -> AgentResult.builder().stateUpdates(Map.of(LEFT, "L")).completed(true).build())
                .addNode("b", ctx -> AgentResult.builder().stateUpdates(Map.of(RIGHT, "R")).completed(true).build())
                .addNode("join", ctx -> AgentResult.ofText(ctx.get(LEFT) + "+" + ctx.get(RIGHT)))
                .addEdge("fork", "a")
                .addEdge("fork", "b")
                .addEdge("a", "join")
                .addEdge("b", "join")
                .checkpointStore(new InMemoryCheckpointStore())
                .listener(listener)
                .build();

        graph.invoke(AgentContext.of("go"), RunOptions.ofRunId("run-i"));
        List<List<String>> invoked = new ArrayList<>(saved);
        saved.clear();
        AgentResult result = finalResult(graph.invokeStream(AgentContext.of("go"), RunOptions.ofRunId("run-s")));

        assertThat(result.text()).isEqualTo("L+R");
        assertThat(saved).containsExactly(List.of("fork"), List.of("a", "b"), List.of("join"));
        assertThat(saved).isEqualTo(invoked);
    }

    @Test
    void approvalPausesOnlyTheGatedBranchOfAStreamedWave() {
        AtomicInteger gatedCalls = new AtomicInteger();
        List<String> ran = new CopyOnWriteArrayList<>();
        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("report", ctx -> {
                    ran.add("report");
                    return AgentResult.ofText("report");
                })
                .addNode("payment.transfer", ctx -> {
                    gatedCalls.incrementAndGet();
                    ran.add("payment.transfer");
                    return AgentResult.ofText("transferred");
                })
                // Gated branch first: visited in order, the other branch would never run.
                .addEdge("fork", "payment.transfer")
                .addEdge("fork", "report")
                .approvalGate(ApprovalGate.requireFor("payment.transfer"))
                .checkpointStore(store)
                .build();

        AgentResult paused = finalResult(graph.invokeStream(AgentContext.of("go"), RunOptions.ofRunId("run-sp")));

        assertThat(paused.isInterrupted()).isTrue();
        assertThat(paused.interrupt().reason()).isEqualTo("approval.required:payment.transfer");
        assertThat(ran).containsExactly("report");
        assertThat(store.load("run-sp").get().nextNodes()).containsExactly("payment.transfer");

        AgentResult resumed = graph.resume("run-sp", ResumeOptions.ofApproval("payment.transfer"));

        assertThat(resumed.text()).isEqualTo("transferred");
        assertThat(gatedCalls.get()).isEqualTo(1);
        assertThat(ran).containsExactly("report", "payment.transfer");
    }

    @Test
    void aBudgetBreachInOneStreamedBranchLetsTheOtherFinish() {
        List<String> ran = new CopyOnWriteArrayList<>();
        BudgetPolicy budget = BudgetPolicy.hierarchical(
                BudgetLimits.builder().perRun(10).build(),
                (node, ctx) -> node.equals("expensive") ? 100.0 : 1.0,
                CostMeter.perCall());
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("cheap", ctx -> {
                    ran.add("cheap");
                    return AgentResult.ofText("cheap");
                })
                .addNode("expensive", ctx -> {
                    ran.add("expensive");
                    return AgentResult.ofText("expensive");
                })
                .addEdge("fork", "expensive")
                .addEdge("fork", "cheap")
                .budgetPolicy(budget)
                .build();

        AgentResult result = finalResult(graph.invokeStream(AgentContext.of("go")));

        assertThat(result.isInterrupted()).isTrue();
        assertThat(result.interrupt().reason()).startsWith("budget.exceeded");
        assertThat(ran).containsExactly("cheap");
    }

    @Test
    void aFailingStreamedBranchFailsTheRunOnceTheOtherHasFinished() {
        List<String> ran = new CopyOnWriteArrayList<>();
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("broken", ctx -> {
                    throw new IllegalStateException("broken branch");
                })
                .addNode("fine", ctx -> {
                    ran.add("fine");
                    return AgentResult.ofText("fine");
                })
                .addEdge("fork", "broken")
                .addEdge("fork", "fine")
                .errorPolicy(ErrorPolicy.FAIL_FAST)
                .build();

        AgentResult result = finalResult(graph.invokeStream(AgentContext.of("go")));

        assertThat(result.hasError()).isTrue();
        assertThat(result.error().nodeName()).isEqualTo("broken");
        assertThat(ran).containsExactly("fine");
    }

    @Test
    void aNodeSharingItsFrontierWithAWaitingJoinIsScoped() {
        // "join" waits on the frontier for "c", so "c" runs alone but does not have the frontier to itself.
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", streaming("fork"))
                .addNode("b", streaming("b"))
                .addNode("a", streaming("a"))
                .addNode("c", streaming("c", "c1"))
                .addNode("join", streaming("join", "j"))
                .addEdge("fork", "b")
                .addEdge("fork", "a")
                .addEdge("b", "c")
                .addEdge("c", "join")
                .addEdge("a", "join")
                .build();

        List<AgentEvent> events = graph.invokeStream(AgentContext.of("go")).collectList().block();

        assertThat(events).contains(new AgentEvent.Scoped("c", AgentEvent.token("c1")));
        assertThat(events).doesNotContain(AgentEvent.token("c1"));
        assertThat(events).containsSubsequence(AgentEvent.transition("c", "join"), AgentEvent.token("j"));
    }

    private static Agent streaming(String text, String... chunks) {
        return new Agent() {
            @Override
            public AgentResult execute(AgentContext context) {
                return AgentResult.ofText(text);
            }

            @Override
            public Flux<AgentEvent> executeStream(AgentContext context) {
                return Flux.fromArray(chunks).<AgentEvent>map(AgentEvent::token)
                        .delayElements(Duration.ofMillis(5))
                        .concatWith(Flux.just(AgentEvent.completed(AgentResult.ofText(text))));
            }
        };
    }

    private static List<String> tokensOf(String node, List<AgentEvent> events) {
        return events.stream()
                .map(AgentEvent.Scoped.class::cast)
                .filter(scoped -> scoped.node().equals(node))
                .map(scoped -> ((AgentEvent.Token) scoped.event()).chunk())
                .toList();
    }

    private static AgentResult finalResult(Flux<AgentEvent> stream) {
        AgentEvent last = stream.blockLast();
        assertThat(last).isInstanceOf(AgentEvent.Completed.class);
        return ((AgentEvent.Completed) last).result();
    }
}
