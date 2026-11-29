package io.github.datallmhub.agentflow4j.graph;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.InterruptRequest;
import org.jspecify.annotations.Nullable;

/**
 * The state a run resumes from. {@code nextNodes} is the frontier the graph
 * continues with: a single node for a sequential run, several when independent
 * branches are in flight. {@code completedNodes} is the memo of nodes that
 * already ran, so a rerun after a rejection does not repeat their side effects.
 *
 * <p>{@code resultRoutes} keeps, for a completed node whose transition was
 * chosen by an {@link Edge.OnResult}, the node it led to: the result itself is
 * gone by the time the node is skipped, and it must still take the same way.
 *
 * <p>{@code revision} tells one stored version of this checkpoint from the
 * next, see {@link CheckpointStore#saveIfUnchanged(Checkpoint)}. It stays 0
 * for a run that never asked for a conditional save.
 *
 * <p>A checkpoint without an {@code interrupt} was written while the run was
 * executing: the nodes of its frontier may have started.
 */
public record Checkpoint(
        String runId,
        List<String> nextNodes,
        AgentContext context,
        int iterations,
        @Nullable InterruptRequest interrupt,
        Set<String> completedNodes,
        Map<String, String> resultRoutes,
        long revision) {

    public Checkpoint {
        Objects.requireNonNull(runId, "runId");
        nextNodes = List.copyOf(Objects.requireNonNull(nextNodes, "nextNodes"));
        if (nextNodes.isEmpty()) {
            throw new IllegalArgumentException("nextNodes must not be empty");
        }
        Objects.requireNonNull(context, "context");
        completedNodes = Set.copyOf(completedNodes == null ? Set.of() : completedNodes);
        resultRoutes = Map.copyOf(resultRoutes == null ? Map.of() : resultRoutes);
        if (iterations < 0) {
            throw new IllegalArgumentException("iterations must be >= 0");
        }
        if (revision < 0) {
            throw new IllegalArgumentException("revision must be >= 0");
        }
    }

    public Checkpoint(String runId, List<String> nextNodes, AgentContext context, int iterations,
                      @Nullable InterruptRequest interrupt, Set<String> completedNodes) {
        this(runId, nextNodes, context, iterations, interrupt, completedNodes, Map.of(), 0L);
    }

    public Checkpoint(String runId, String nextNode, AgentContext context, int iterations,
                      @Nullable InterruptRequest interrupt) {
        this(runId, List.of(Objects.requireNonNull(nextNode, "nextNode")), context, iterations,
                interrupt, Set.of());
    }

    public Checkpoint(String runId, List<String> nextNodes, AgentContext context, int iterations,
                      @Nullable InterruptRequest interrupt) {
        this(runId, nextNodes, context, iterations, interrupt, Set.of());
    }

    /** The first node of the frontier; the whole frontier is {@link #nextNodes()}. */
    public String nextNode() {
        return nextNodes.get(0);
    }

    public boolean isInterrupted() {
        return interrupt != null;
    }

    /** The same checkpoint at another {@link #revision()}. */
    public Checkpoint withRevision(long revision) {
        return new Checkpoint(runId, nextNodes, context, iterations, interrupt, completedNodes,
                resultRoutes, revision);
    }
}
