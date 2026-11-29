package io.github.datallmhub.agentflow4j.benchmarks;

import java.util.concurrent.TimeUnit;

import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.graph.AgentGraph;
import io.github.datallmhub.agentflow4j.graph.ApprovalGate;
import io.github.datallmhub.agentflow4j.graph.InMemoryCheckpointStore;
import io.github.datallmhub.agentflow4j.graph.ResumeOptions;
import io.github.datallmhub.agentflow4j.graph.RunOptions;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * What the engine itself costs: every node returns at once and no model is
 * called, so these numbers are the overhead a run adds around its nodes.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class GraphBenchmark {

    private static final Agent NO_OP = ctx -> AgentResult.ofText("done");
    private static final AgentContext INPUT = AgentContext.of("go");

    private AgentGraph sequential;
    private AgentGraph fanOut;
    private AgentGraph gated;
    private long runs;

    @Setup
    public void buildGraphs() {
        sequential = sequentialGraph(5).build();
        AgentGraph.Builder fork = AgentGraph.builder().addNode("fork", NO_OP).addNode("join", NO_OP);
        for (int i = 0; i < 8; i++) {
            fork.addNode("branch" + i, NO_OP).addEdge("fork", "branch" + i).addEdge("branch" + i, "join");
        }
        fanOut = fork.maxConcurrency(8).build();
        gated = AgentGraph.builder()
                .addNode("plan", NO_OP)
                .addNode("pay", NO_OP)
                .addEdge("plan", "pay")
                .approvalGate(ApprovalGate.requireFor("pay"))
                .checkpointStore(new InMemoryCheckpointStore())
                .build();
    }

    private static AgentGraph.Builder sequentialGraph(int nodes) {
        AgentGraph.Builder builder = AgentGraph.builder();
        for (int i = 0; i < nodes; i++) {
            builder.addNode("n" + i, NO_OP);
            if (i > 0) {
                builder.addEdge("n" + (i - 1), "n" + i);
            }
        }
        return builder;
    }

    /** Building a graph of ten nodes, validation included. */
    @Benchmark
    public AgentGraph buildTenNodes() {
        return sequentialGraph(10).build();
    }

    /** Five nodes one after the other. */
    @Benchmark
    public AgentResult runFiveNodesInSequence() {
        return sequential.invoke(INPUT);
    }

    /** A fork, eight branches on a pool of eight threads, a join. */
    @Benchmark
    public AgentResult runEightBranchesInParallel() {
        return fanOut.invoke(INPUT);
    }

    /** A run that pauses on an approval, then is resumed: two checkpoints written, one read. */
    @Benchmark
    public AgentResult pauseOnApprovalThenResume() {
        String runId = "run-" + runs++;
        gated.invoke(INPUT, RunOptions.ofRunId(runId));
        return gated.resume(runId, ResumeOptions.ofApproval("pay"));
    }
}
