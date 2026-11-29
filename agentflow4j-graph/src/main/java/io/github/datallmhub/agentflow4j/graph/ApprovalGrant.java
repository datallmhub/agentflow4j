package io.github.datallmhub.agentflow4j.graph;

import java.util.Objects;

import io.github.datallmhub.agentflow4j.core.Experimental;
import org.jspecify.annotations.Nullable;

/**
 * An approval about to be given through
 * {@link AgentGraph#resume(String, ResumeOptions)}: for a gated node, or for
 * a tool a {@link ToolPolicy} holds back. Exactly one of {@code nodeName} and
 * {@code toolName} is set.
 *
 * @param runId    the run being resumed
 * @param nodeName the node the approval opens, {@code null} for a tool
 * @param toolName the tool the approval opens, {@code null} for a node
 * @param approver who approves, as passed to {@link ResumeOptions#approvedBy(String)};
 *                 {@code null} when the caller did not say
 */
@Experimental
public record ApprovalGrant(String runId, @Nullable String nodeName, @Nullable String toolName,
                            @Nullable String approver) {

    public ApprovalGrant {
        Objects.requireNonNull(runId, "runId");
        if ((nodeName == null) == (toolName == null)) {
            throw new IllegalArgumentException("an approval is for a node or for a tool");
        }
    }

    /** An approval for a node. */
    public ApprovalGrant(String runId, String nodeName, @Nullable String approver) {
        this(runId, Objects.requireNonNull(nodeName, "nodeName"), null, approver);
    }

    /** An approval for a tool. */
    public static ApprovalGrant ofTool(String runId, String toolName, @Nullable String approver) {
        return new ApprovalGrant(runId, null, Objects.requireNonNull(toolName, "toolName"), approver);
    }

    public boolean isForTool() {
        return toolName != null;
    }
}
