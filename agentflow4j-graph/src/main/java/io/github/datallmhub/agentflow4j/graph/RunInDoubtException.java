package io.github.datallmhub.agentflow4j.graph;

import java.util.List;

import io.github.datallmhub.agentflow4j.core.Experimental;

/**
 * Thrown by {@link AgentGraph#resume(String, ResumeOptions)} on a graph built
 * with {@link AgentGraph.Builder#exclusiveResume(boolean)} when the run was
 * executing at its last checkpoint: either another caller is running it right
 * now, or the process that ran it stopped in the middle of {@link #nodes()}.
 * Their side effects may or may not have happened, and the graph cannot tell.
 *
 * <p>Once the outcome is known, {@link ResumeOptions#takingOver()} runs those
 * nodes again, and {@link ResumeOptions#settling} continues after a node that
 * did complete.
 */
@Experimental
public final class RunInDoubtException extends RuntimeException {

    private final String runId;
    private final List<String> nodes;

    public RunInDoubtException(String runId, List<String> nodes) {
        super("Run '" + runId + "' was executing " + nodes + " at its last checkpoint: it is still"
                + " running elsewhere, or it stopped before they finished and their side effects are"
                + " unknown. Resume with ResumeOptions.takingOver() to run them again, or with"
                + " ResumeOptions.settling(node, result) if they completed.");
        this.runId = runId;
        this.nodes = List.copyOf(nodes);
    }

    public String runId() {
        return runId;
    }

    /** The nodes that may have started. */
    public List<String> nodes() {
        return nodes;
    }
}
