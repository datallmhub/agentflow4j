package io.github.datallmhub.agentflow4j.graph;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.datallmhub.agentflow4j.core.AgentResult;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.messages.Message;

/**
 * Settings for {@link AgentGraph#resume(String, ResumeOptions)}.
 *
 * <pre>{@code
 * graph.resume("ticket-42", ResumeOptions.ofApproval("payment.transfer")
 *         .withMessages(new UserMessage("approved by alice")));
 * }</pre>
 *
 * @param approvedNodes nodes marked as approved so the built-in
 *                      {@link ApprovalGate} factories let them run
 * @param messages      appended to the checkpointed context before the run
 *                      continues
 * @param takeOver      resume a run that was executing at its last checkpoint,
 *                      see {@link #takingOver()}
 * @param approver      who gives the approvals, see {@link #approvedBy(String)}
 * @param approvedTools tools approved for the run, see {@link #ofToolApproval(String)}
 * @param settledNodes  results of nodes in doubt that did complete, see
 *                      {@link #settling(String, AgentResult)}
 */
public record ResumeOptions(Set<String> approvedNodes, List<Message> messages,
                            Map<String, String> rejectedNodes, Set<String> invalidatedNodes,
                            boolean takeOver, @Nullable String approver, Set<String> approvedTools,
                            Map<String, AgentResult> settledNodes) {

    private static final ResumeOptions NONE =
            new ResumeOptions(Set.of(), List.of(), Map.of(), Set.of(), false, null, Set.of(), Map.of());

    public ResumeOptions {
        approvedNodes = Set.copyOf(Objects.requireNonNull(approvedNodes, "approvedNodes"));
        messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
        rejectedNodes = Map.copyOf(rejectedNodes == null ? Map.of() : rejectedNodes);
        invalidatedNodes = Set.copyOf(invalidatedNodes == null ? Set.of() : invalidatedNodes);
        approvedTools = Set.copyOf(approvedTools == null ? Set.of() : approvedTools);
        settledNodes = Map.copyOf(settledNodes == null ? Map.of() : settledNodes);
    }

    public ResumeOptions(Set<String> approvedNodes, List<Message> messages,
                         Map<String, String> rejectedNodes, Set<String> invalidatedNodes,
                         boolean takeOver, @Nullable String approver, Set<String> approvedTools) {
        this(approvedNodes, messages, rejectedNodes, invalidatedNodes, takeOver, approver, approvedTools, Map.of());
    }

    public ResumeOptions(Set<String> approvedNodes, List<Message> messages,
                         Map<String, String> rejectedNodes, Set<String> invalidatedNodes) {
        this(approvedNodes, messages, rejectedNodes, invalidatedNodes, false, null, Set.of());
    }

    /**
     * Names who gives the approvals of this resume. The name reaches the
     * {@link ApprovalVerifier} of the graph, its listeners and its run log.
     * The graph does not authenticate it: pass an identity the application
     * has already established.
     */
    @io.github.datallmhub.agentflow4j.core.Experimental
    public ResumeOptions approvedBy(String approver) {
        return new ResumeOptions(approvedNodes, messages, rejectedNodes, invalidatedNodes, takeOver,
                Objects.requireNonNull(approver, "approver"), approvedTools, settledNodes);
    }

    /**
     * Approves a tool that a {@link ToolPolicy} held back with
     * {@link ToolPolicy.Decision#requireApproval(String)}. The approval lasts
     * for the rest of the run: later calls of that tool do not pause it again.
     */
    @io.github.datallmhub.agentflow4j.core.Experimental
    public static ResumeOptions ofToolApproval(String tool) {
        return NONE.withToolApproval(tool);
    }

    @io.github.datallmhub.agentflow4j.core.Experimental
    public ResumeOptions withToolApproval(String tool) {
        Set<String> tools = new LinkedHashSet<>(approvedTools);
        tools.add(Objects.requireNonNull(tool, "tool"));
        return new ResumeOptions(approvedNodes, messages, rejectedNodes, invalidatedNodes, takeOver,
                approver, tools, settledNodes);
    }

    public ResumeOptions(Set<String> approvedNodes, List<Message> messages) {
        this(approvedNodes, messages, Map.of(), Set.of());
    }

    /**
     * On a graph built with {@code exclusiveResume}, resumes a run that was
     * executing at its last checkpoint instead of failing with
     * {@link RunInDoubtException}. The nodes of its frontier run again: use it
     * once you know they are not running elsewhere and that repeating them is
     * acceptable.
     */
    @io.github.datallmhub.agentflow4j.core.Experimental
    public ResumeOptions takingOver() {
        return new ResumeOptions(approvedNodes, messages, rejectedNodes, invalidatedNodes, true, approver, approvedTools,
                settledNodes);
    }

    /**
     * On a graph built with {@code exclusiveResume}, says that a node named by
     * {@link RunInDoubtException} did complete, and with which result. The
     * node does not run again: its result goes through the state policy, the
     * checkpoint, the run log and the listeners like one it returned itself,
     * and the run continues from the next node.
     *
     * <p>When several branches are in doubt, settle each of them, or add
     * {@link #takingOver()} to run the others again.
     *
     * @param result what the node completed with, neither failed nor interrupted
     */
    @io.github.datallmhub.agentflow4j.core.Experimental
    public ResumeOptions settling(String node, AgentResult result) {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(result, "result");
        if (result.hasError() || result.isInterrupted()) {
            throw new IllegalArgumentException("Node '" + node + "' can only be settled with the result of a"
                    + " completed node, not with a failed or interrupted one");
        }
        Map<String, AgentResult> settled = new LinkedHashMap<>(settledNodes);
        settled.put(node, result);
        return new ResumeOptions(approvedNodes, messages, rejectedNodes, invalidatedNodes, takeOver, approver,
                approvedTools, settled);
    }

    /** Rejects a gated node: the run continues at the target declared by
     * {@code AgentGraph.Builder.onRejection(node, target)}, or ends. */
    public static ResumeOptions ofRejection(String node, String reason) {
        return NONE.withRejection(node, reason);
    }

    public ResumeOptions withRejection(String node, String reason) {
        Map<String, String> rejections = new LinkedHashMap<>(rejectedNodes);
        rejections.put(Objects.requireNonNull(node, "node"), Objects.requireNonNull(reason, "reason"));
        return new ResumeOptions(approvedNodes, messages, rejections, invalidatedNodes, takeOver, approver, approvedTools, settledNodes);
    }

    /** Forces a node that already ran to run again on this resume. */
    public ResumeOptions withInvalidated(String node) {
        Set<String> invalidated = new LinkedHashSet<>(invalidatedNodes);
        invalidated.add(Objects.requireNonNull(node, "node"));
        return new ResumeOptions(approvedNodes, messages, rejectedNodes, invalidated, takeOver, approver, approvedTools, settledNodes);
    }

    public static ResumeOptions none() {
        return NONE;
    }

    public static ResumeOptions ofApproval(String node) {
        return NONE.withApproval(node);
    }

    public static ResumeOptions ofMessages(Message... messages) {
        return NONE.withMessages(messages);
    }

    public ResumeOptions withApproval(String node) {
        Set<String> nodes = new LinkedHashSet<>(approvedNodes);
        nodes.add(Objects.requireNonNull(node, "node"));
        return new ResumeOptions(nodes, messages, rejectedNodes, invalidatedNodes, takeOver, approver, approvedTools, settledNodes);
    }

    public ResumeOptions withMessages(Message... additional) {
        List<Message> all = new ArrayList<>(messages);
        all.addAll(List.of(additional));
        return new ResumeOptions(approvedNodes, all, rejectedNodes, invalidatedNodes, takeOver, approver, approvedTools, settledNodes);
    }
}
