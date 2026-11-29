package io.github.datallmhub.agentflow4j.graph;

import java.util.Objects;

import io.github.datallmhub.agentflow4j.core.Experimental;
import org.jspecify.annotations.Nullable;

/**
 * An approval about to be given to a gated node through
 * {@link AgentGraph#resume(String, ResumeOptions)}.
 *
 * @param runId    the run being resumed
 * @param nodeName the node the approval opens
 * @param approver who approves, as passed to {@link ResumeOptions#approvedBy(String)};
 *                 {@code null} when the caller did not say
 */
@Experimental
public record ApprovalGrant(String runId, String nodeName, @Nullable String approver) {

    public ApprovalGrant {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(nodeName, "nodeName");
    }
}
