package io.github.datallmhub.agentflow4j.graph;

import java.util.Map;

import io.github.datallmhub.agentflow4j.core.Experimental;

/**
 * Thrown in place of running a tool when a {@link ToolPolicy} asks for an
 * approval first. Unlike a {@link ToolPolicyViolation}, it is not handed back
 * to the model as a failed tool call: it ends the turn, and the agent that
 * made the call turns it into an interrupt of the run.
 */
@Experimental
public final class ToolApprovalRequiredException extends RuntimeException {

    private final transient ToolApprovalRequest request;

    public ToolApprovalRequiredException(String toolName, Map<String, Object> arguments, String reason) {
        super("tool '" + toolName + "' requires approval: " + reason);
        this.request = new ToolApprovalRequest(toolName, arguments, reason);
    }

    public ToolApprovalRequest request() {
        return request;
    }

    /** The approval request behind {@code failure}, wherever it sits in its causes; {@code null} when there is none. */
    public static ToolApprovalRequiredException findIn(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof ToolApprovalRequiredException required) {
                return required;
            }
        }
        return null;
    }
}
