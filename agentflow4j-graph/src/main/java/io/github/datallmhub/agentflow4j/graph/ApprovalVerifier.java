package io.github.datallmhub.agentflow4j.graph;

import io.github.datallmhub.agentflow4j.core.Experimental;

/**
 * Decides whether an approval may be given. The graph calls it from
 * {@link AgentGraph#resume(String, ResumeOptions)} for every node and every
 * tool the caller approves, before it is marked approved and before anything
 * runs.
 * Throwing refuses: the exception reaches the caller of {@code resume} and the
 * run stays paused.
 *
 * <p>This is where an application checks who is approving: that the approver
 * is authenticated, holds the role this node asks for, and decides in time.
 *
 * <pre>{@code
 * ApprovalVerifier verifier = grant -> {
 *     String what = grant.isForTool() ? grant.toolName() : grant.nodeName();
 *     if (!approvers.mayApprove(grant.approver(), what)) {
 *         throw new AccessDeniedException(grant.approver() + " may not approve " + what);
 *     }
 * };
 * }</pre>
 *
 * <p>A graph built with a verifier also takes approvals from {@code resume}
 * alone: the approval markers, for nodes and for tools, are dropped from the
 * context a run starts with, and a node that writes one fails.
 */
@Experimental
@FunctionalInterface
public interface ApprovalVerifier {

    void verify(ApprovalGrant grant);
}
