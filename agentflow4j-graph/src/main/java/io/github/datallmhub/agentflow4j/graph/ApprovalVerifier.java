package io.github.datallmhub.agentflow4j.graph;

import io.github.datallmhub.agentflow4j.core.Experimental;

/**
 * Decides whether an approval may be given. The graph calls it from
 * {@link AgentGraph#resume(String, ResumeOptions)} for every node the caller
 * approves, before the node is marked approved and before anything runs.
 * Throwing refuses: the exception reaches the caller of {@code resume} and the
 * run stays paused.
 *
 * <p>This is where an application checks who is approving: that the approver
 * is authenticated, holds the role this node asks for, and decides in time.
 *
 * <pre>{@code
 * ApprovalVerifier verifier = grant -> {
 *     if (!approvers.mayApprove(grant.approver(), grant.nodeName())) {
 *         throw new AccessDeniedException(grant.approver() + " may not approve " + grant.nodeName());
 *     }
 * };
 * }</pre>
 *
 * <p>A graph built with a verifier also takes approvals from {@code resume}
 * alone: the approval marker is dropped from the context a run starts with,
 * and a node that writes it fails.
 */
@Experimental
@FunctionalInterface
public interface ApprovalVerifier {

    void verify(ApprovalGrant grant);
}
