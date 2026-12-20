package io.github.datallmhub.agentflow4j.graph;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentError;
import io.github.datallmhub.agentflow4j.core.AgentEvent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.InterruptRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

public final class AgentGraph implements Agent {

    private static final Logger log = LoggerFactory.getLogger(AgentGraph.class);

    private final String name;
    private final Map<String, Node> nodes;
    private final List<Edge> edges;
    private final String entryNode;
    private final ErrorPolicy errorPolicy;
    private final StatePolicy statePolicy;
    private final ApprovalGate approvalGate;
    private final int maxIterations;
    private final int maxConcurrency;
    private final Map<String, String> rejectionRoutes;
    private final GraphRouting routing;
    private final ListenerDispatcher dispatcher;
    private final NodeRunner nodeRunner;
    private final CheckpointCoordinator checkpoints;
    @Nullable
    private final CheckpointStore checkpointStore;
    @Nullable
    private final RunLogStore runLogStore;
    private final boolean exclusiveResume;
    @Nullable
    private final ApprovalVerifier approvalVerifier;

    private AgentGraph(Builder b) {
        this.name = b.name;
        this.nodes = Map.copyOf(b.nodes);
        this.edges = List.copyOf(b.edges);
        this.entryNode = Objects.requireNonNull(b.entryNode,
                "entryNode must be set (first addNode is used by default)");
        this.errorPolicy = b.errorPolicy;
        RetryPolicy retryPolicy = b.retryPolicy != null ? b.retryPolicy : RetryPolicy.none();
        this.statePolicy = b.statePolicy;
        this.approvalGate = b.approvalGate;
        this.maxIterations = b.maxIterations;
        this.maxConcurrency = b.maxConcurrency;
        this.rejectionRoutes = Map.copyOf(b.rejectionRoutes);
        this.routing = new GraphRouting(this.nodes.keySet(), this.edges);
        this.dispatcher = new ListenerDispatcher(this.name, b.listeners);
        this.nodeRunner = new NodeRunner(this.name, this.errorPolicy, retryPolicy, b.budgetPolicy);
        this.checkpointStore = b.checkpointStore;
        this.runLogStore = b.runLogStore;
        this.exclusiveResume = b.exclusiveResume;
        this.approvalVerifier = b.approvalVerifier;
        this.checkpoints = new CheckpointCoordinator(this.exclusiveResume, this.dispatcher);

        validate();
    }

    private void validate() {
        if (exclusiveResume && checkpointStore == null) {
            throw new IllegalStateException("exclusiveResume needs a CheckpointStore");
        }
        if (!nodes.containsKey(entryNode)) {
            throw new IllegalStateException("Entry node '" + entryNode + "' is not registered");
        }
        for (Map.Entry<String, String> route : rejectionRoutes.entrySet()) {
            if (!nodes.containsKey(route.getKey()) || !nodes.containsKey(route.getValue())) {
                throw new IllegalStateException("Rejection route between unknown nodes: "
                        + route.getKey() + " -> " + route.getValue());
            }
        }
        for (Edge edge : edges) {
            if (!nodes.containsKey(edge.from())) {
                throw new IllegalStateException("Edge from unknown node: " + edge.from());
            }
            if (!nodes.containsKey(edge.to())) {
                throw new IllegalStateException("Edge to unknown node: " + edge.to());
            }
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public String name() {
        return name;
    }

    /** The entry node the graph starts from. */
    public String entryNode() {
        return entryNode;
    }

    /** Node names declared in this graph, for introspection / visualization. */
    public java.util.Set<String> nodeNames() {
        return nodes.keySet();
    }

    /**
     * The edges of this graph, for introspection / visualization. The returned
     * list is immutable; edge predicates are not exposed beyond {@code from()}
     * / {@code to()}.
     */
    public List<Edge> edges() {
        return edges;
    }

    /**
     * Exports the graph structure as a Graphviz DOT string for debugging and
     * visualization. Paste the output into any Graphviz renderer (e.g.
     * <a href="https://dreampuf.github.io/GraphvizOnline/">GraphvizOnline</a>).
     *
     * <ul>
     *   <li>The entry node is drawn with a bold border.</li>
     *   <li>Conditional edges are dashed; OnResult edges are dotted.</li>
     *   <li>Graph-level policies (ApprovalGate, ErrorPolicy) appear as a
     *       graph attribute when non-default.</li>
     * </ul>
     */
    public String toDot() {
        StringBuilder sb = new StringBuilder();
        sb.append("digraph ").append(quoteDot(name)).append(" {\n");
        sb.append("  rankdir=LR;\n");

        // Graph-level policy annotations
        List<String> policies = new ArrayList<>();
        if (approvalGate != ApprovalGate.NONE) {
            policies.add("ApprovalGate");
        }
        if (errorPolicy != ErrorPolicy.FAIL_FAST) {
            policies.add("ErrorPolicy=" + errorPolicy);
        }
        if (statePolicy != StatePolicy.ALLOW_ALL) {
            policies.add("StatePolicy");
        }
        if (!policies.isEmpty()) {
            sb.append("  label=").append(quoteDot(String.join(", ", policies))).append(";\n");
        }

        // Nodes
        for (String node : nodes.keySet()) {
            sb.append("  ").append(quoteDot(node));
            List<String> attrs = new ArrayList<>();
            attrs.add("label=" + quoteDot(node));
            if (node.equals(entryNode)) {
                attrs.add("style=bold");
            }
            if (rejectionRoutes.containsKey(node)) {
                attrs.add("fillcolor=orange");
                attrs.add("style=filled");
                attrs.add("tooltip=" + quoteDot("rejection -> " + rejectionRoutes.get(node)));
            }
            sb.append(" [").append(String.join(", ", attrs)).append("];\n");
        }

        // Edges
        for (Edge edge : edges) {
            sb.append("  ").append(quoteDot(edge.from())).append(" -> ").append(quoteDot(edge.to()));
            if (edge instanceof Edge.Conditional) {
                sb.append(" [style=dashed, label=" + quoteDot("conditional") + "]");
            }
            else if (edge instanceof Edge.OnResult) {
                sb.append(" [style=dotted, label=" + quoteDot("onResult") + "]");
            }
            sb.append(";\n");
        }

        // Rejection routes as special edges
        for (Map.Entry<String, String> route : rejectionRoutes.entrySet()) {
            sb.append("  ").append(quoteDot(route.getKey())).append(" -> ")
              .append(quoteDot(route.getValue()))
              .append(" [style=dashed, color=red, label=" + quoteDot("rejection") + "];\n");
        }

        sb.append("}\n");
        return sb.toString();
    }

    private static String quoteDot(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    public AgentResult invoke(AgentContext initial) {
        return invoke(initial, RunOptions.defaults());
    }

    /**
     * Runs the graph with per-run settings. With a {@link RunOptions#runId() runId},
     * the run is checkpointed (if a {@link CheckpointStore} is configured) and its
     * {@link RunLogStore} entries are queryable via {@link #runLog(String)}; neither
     * store is required.
     */
    public AgentResult invoke(AgentContext initial, RunOptions options) {
        Objects.requireNonNull(initial, "initial");
        Objects.requireNonNull(options, "options");
        String runId = options.runId();
        AgentContext start = withoutUnverifiedApprovals(initial);
        long revision = 0L;
        if (runId != null && checkpointStore != null) {
            revision = checkpoints.start(checkpointStore,
                    new Checkpoint(runId, entryNode, start, 0, null)).revision();
        }
        return run(start, List.of(entryNode), 0, runId, deadline(options.timeout()),
                Set.of(), Map.of(), revision, recorderFor(runId));
    }

    private RunRecorder recorderFor(@Nullable String runId) {
        return RunRecorder.forRun(runId != null ? runId : java.util.UUID.randomUUID().toString(), runLogStore);
    }

    /**
     * With an {@link ApprovalVerifier}, approvals come from {@code resume}
     * alone: a marker the caller put in the starting context is dropped.
     */
    private AgentContext withoutUnverifiedApprovals(AgentContext context) {
        if (approvalVerifier == null || (!context.state().contains(ApprovalGate.APPROVED_KEY)
                && !context.state().contains(ToolPolicy.APPROVED_TOOLS_KEY))) {
            return context;
        }
        return context.withState(context.state()
                .remove(ApprovalGate.APPROVED_KEY)
                .remove(ToolPolicy.APPROVED_TOOLS_KEY));
    }

    @Override
    public AgentResult execute(AgentContext context) {
        return invoke(context);
    }

    @Override
    public Flux<AgentEvent> executeStream(AgentContext context) {
        return invokeStream(context);
    }

    public AgentResult resume(String runId) {
        return resume(runId, ResumeOptions.none());
    }

    /**
     * Continues a checkpointed run from its next node. Nodes listed in
     * {@link ResumeOptions#approvedNodes()} are marked as approved so the
     * built-in {@link ApprovalGate} factories ({@link ApprovalGate#requireFor},
     * {@link ApprovalGate#when}) let them run. A custom gate that ignores
     * {@link ApprovalGate#APPROVED_KEY} must arrange its own bypass signal.
     *
     * <p>On a graph built with {@link Builder#exclusiveResume(boolean)}, the
     * call first claims the run: of several callers resuming the same paused
     * run, one continues and the others fail with
     * {@link CheckpointConflictException} or {@link RunInDoubtException}
     * before any node runs.
     */
    public AgentResult resume(String runId, ResumeOptions options) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(options, "options");
        Checkpoint cp = requireCheckpointStore().load(runId)
                .orElseThrow(() -> new IllegalStateException(
                        "No checkpoint found for runId=" + runId));
        if (exclusiveResume && !cp.isInterrupted() && !options.takeOver()) {
            throw new RunInDoubtException(runId, cp.nextNodes());
        }
        List<ApprovalGrant> grants = new ArrayList<>();
        for (String approved : options.approvedNodes()) {
            ApprovalGrant grant = new ApprovalGrant(runId, approved, options.approver());
            if (approvalVerifier != null) {
                // A refusal is thrown from here: nothing is claimed, marked or run.
                approvalVerifier.verify(grant);
            }
            grants.add(grant);
        }
        for (String tool : options.approvedTools()) {
            ApprovalGrant grant = ApprovalGrant.ofTool(runId, tool, options.approver());
            if (approvalVerifier != null) {
                approvalVerifier.verify(grant);
            }
            grants.add(grant);
        }
        if (exclusiveResume) {
            // Written before anything executes: it marks the run as executing
            // and moves its revision, so a second caller cannot get through.
            cp = checkpoints.save(requireCheckpointStore(), new Checkpoint(cp.runId(), cp.nextNodes(),
                    cp.context(), cp.iterations(), null, cp.completedNodes(), cp.resultRoutes(),
                    cp.revision()));
        }
        RunRecorder recorder = recorderFor(runId);
        for (ApprovalGrant grant : grants) {
            if (grant.isForTool()) {
                log.info("graph.approval.granted: graph={} tool={}", name, grant.toolName());
                recorder.toolApprovalGranted(grant.toolName(), grant.approver());
            }
            else {
                log.info("graph.approval.granted: graph={} node={}", name, grant.nodeName());
                recorder.approvalGranted(grant.nodeName(), grant.approver());
            }
            dispatcher.notifyApprovalGranted(grant);
        }
        AgentContext context = cp.context();
        if (!options.approvedTools().isEmpty()) {
            Set<String> tools = new java.util.LinkedHashSet<>();
            Set<String> already = context.get(ToolPolicy.APPROVED_TOOLS_KEY);
            if (already != null) {
                tools.addAll(already);
            }
            tools.addAll(options.approvedTools());
            context = context.with(ToolPolicy.APPROVED_TOOLS_KEY, java.util.Collections.unmodifiableSet(tools));
        }
        if (!options.approvedNodes().isEmpty()) {
            java.util.Set<String> existing = context.get(ApprovalGate.APPROVED_KEY);
            java.util.Set<String> merged = new java.util.LinkedHashSet<>();
            if (existing != null) {
                merged.addAll(existing);
            }
            merged.addAll(options.approvedNodes());
            context = context.with(ApprovalGate.APPROVED_KEY,
                    java.util.Collections.unmodifiableSet(merged));
        }
        if (!options.messages().isEmpty()) {
            context = context.withMessages(options.messages());
        }
        Set<String> completed = new java.util.LinkedHashSet<>(cp.completedNodes());
        completed.removeAll(options.invalidatedNodes());
        List<String> frontier = new ArrayList<>(cp.nextNodes());
        for (Map.Entry<String, String> rejection : options.rejectedNodes().entrySet()) {
            String rejected = rejection.getKey();
            frontier.remove(rejected);
            String target = rejectionRoutes.get(rejected);
            log.info("graph.approval.rejected: graph={} node={} reason={} route={}",
                    name, rejected, rejection.getValue(), target);
            if (target != null) {
                // The route may lead back through nodes that already ran: the memo keeps them from repeating.
                GraphRouting.addUnique(frontier, target);
            }
        }
        if (frontier.isEmpty()) {
            checkpoints.delete(requireCheckpointStore(), runId, cp.revision());
            String reason = "approval.rejected:" + String.join(",", options.rejectedNodes().keySet());
            return AgentResult.interrupted(new InterruptRequest(reason, options.rejectedNodes()));
        }
        return run(context, frontier, cp.iterations(), runId, null, completed, cp.resultRoutes(),
                cp.revision(), recorder);
    }

    @Nullable
    private static Long deadline(@Nullable Duration timeout) {
        return timeout != null ? System.nanoTime() + timeout.toNanos() : null;
    }

    private CheckpointStore requireCheckpointStore() {
        if (checkpointStore == null) {
            throw new IllegalStateException(
                    "AgentGraph has no CheckpointStore; configure one via Builder.checkpointStore(...)");
        }
        return checkpointStore;
    }

    /**
     * Drives the graph one wave at a time: every node of the current frontier
     * runs (in parallel when the frontier holds more than one node), their
     * state updates are merged, and the successors they select form the next
     * frontier. A node with several outgoing {@link Edge.Direct} edges fans
     * out; a node that several branches lead to runs once, after the wave that
     * produced it.
     */
    private AgentResult run(AgentContext context, List<String> startFrontier,
                            int startIterations, @Nullable String runId,
                            @Nullable Long deadlineNanos, Set<String> alreadyCompleted,
                            Map<String, String> startRoutes, long startRevision, RunRecorder recorder) {
        log.info("graph.start: graph={}", name);
        List<String> frontier = List.copyOf(startFrontier);
        // Nodes a previous attempt of this run completed. Each entry is consumed
        // the first time it is skipped, so a loop can still revisit the node.
        Set<String> memo = new java.util.LinkedHashSet<>(alreadyCompleted);
        // What the checkpoint carries, so a later resume skips them in turn.
        Set<String> completed = new java.util.LinkedHashSet<>(alreadyCompleted);
        // The result-based transition each completed node took, for when it is skipped.
        Map<String, String> routes = new LinkedHashMap<>(startRoutes);
        long revision = startRevision;
        AgentResult lastResult = null;
        int iterations = startIterations;
        CheckpointStore store = checkpointStore;

        while (!frontier.isEmpty()) {
            String head = frontier.get(0);
            if (Thread.currentThread().isInterrupted()) {
                AgentError err = AgentError.of(head,
                        new InterruptedException("Graph execution interrupted"));
                recorder.error(head, "interrupted");
                dispatcher.notifyError(head, err);
                return AgentResult.failed(err);
            }
            if (deadlineNanos != null && System.nanoTime() > deadlineNanos) {
                AgentError err = AgentError.of(head,
                        new java.util.concurrent.TimeoutException(
                                "Graph exceeded timeout before entering node '" + head + "'"));
                recorder.error(head, "timeout");
                dispatcher.notifyError(head, err);
                return AgentResult.failed(err);
            }
            if (++iterations > maxIterations) {
                AgentError err = AgentError.of(head,
                        new IllegalStateException("Max iterations exceeded: " + maxIterations));
                recorder.error(head, "max iterations exceeded");
                dispatcher.notifyError(head, err);
                return AgentResult.failed(err);
            }

            // A join waits for every predecessor that is still on this frontier,
            // for instance a branch held back by an ApprovalGate.
            List<String> ready = new ArrayList<>();
            List<String> deferred = new ArrayList<>();
            for (String node : frontier) {
                if (routing.waitsForFrontier(node, frontier)) {
                    deferred.add(node);
                }
                else {
                    ready.add(node);
                }
            }
            if (ready.isEmpty()) {
                // Every node depends on another one of the frontier (a cycle):
                // run them all rather than deadlock.
                ready = new ArrayList<>(frontier);
                deferred.clear();
            }

            List<String> toRun = new ArrayList<>();
            for (String node : ready) {
                if (memo.remove(node)) {
                    log.info("graph.node.skipped: graph={} node={} reason=already completed", name, node);
                    recorder.skipped(node);
                }
                else {
                    toRun.add(node);
                }
            }
            List<NodeAttempt> attempts = toRun.isEmpty() ? List.of()
                    : runWave(toRun, context, recorder, deadlineNanos);

            // A node held back by an ApprovalGate never ran: it stays on the frontier.
            List<String> pending = new ArrayList<>();
            AgentResult pendingInterrupt = null;
            for (NodeAttempt attempt : attempts) {
                if (attempt.approvalRequired) {
                    pending.add(attempt.node);
                    if (pendingInterrupt == null) {
                        pendingInterrupt = attempt.result;
                    }
                }
            }

            List<NodeAttempt> ran = attempts.stream().filter(a -> !a.approvalRequired).toList();
            for (NodeAttempt attempt : ran) {
                if (attempt.result.hasError() && errorPolicy == ErrorPolicy.FAIL_FAST) {
                    recorder.complete("failed at " + attempt.node);
                    dispatcher.notifyGraphComplete(attempt.result);
                    return attempt.result;
                }
            }

            AgentContext merged;
            try {
                merged = mergeWave(context, ran);
            }
            catch (StateConflictException conflict) {
                AgentError err = AgentError.of(conflict.firstNode(), conflict);
                recorder.error(conflict.firstNode(), conflict.getMessage());
                dispatcher.notifyError(conflict.firstNode(), err);
                AgentResult failed = AgentResult.failed(err);
                recorder.complete("failed at " + conflict.firstNode());
                dispatcher.notifyGraphComplete(failed);
                return failed;
            }
            context = merged;
            for (NodeAttempt attempt : ran) {
                lastResult = attempt.result;
                if (!attempt.result.hasError() && !attempt.result.isInterrupted()) {
                    completed.add(attempt.node);
                    String route = routing.resultRouteOf(attempt.node, context, attempt.result);
                    if (route != null) {
                        routes.put(attempt.node, route);
                    }
                    else {
                        routes.remove(attempt.node);
                    }
                }
            }

            // Successors of the nodes that ran; nodes held for approval or waiting
            // on a predecessor keep their place on the next frontier.
            List<String> next = new ArrayList<>(pending);
            for (String waiting : deferred) {
                GraphRouting.addUnique(next, waiting);
            }
            for (String skipped : ready) {
                if (!toRun.contains(skipped) && !pending.contains(skipped)) {
                    for (String successor : routing.successorsOfSkipped(skipped, context, routes)) {
                        GraphRouting.addUnique(next, successor);
                    }
                }
            }
            for (NodeAttempt attempt : ran) {
                if (attempt.result.isInterrupted()) {
                    String reason = attempt.result.interrupt().reason();
                    if (reason.startsWith("budget.exceeded")) {
                        recorder.budgetExceeded(attempt.node, reason);
                        dispatcher.notifyBudgetExceeded(attempt.node, attempt.result.interrupt());
                    }
                    reportToolApprovalRequired(attempt.node, attempt.result.interrupt(), recorder);
                    if (pendingInterrupt == null) {
                        pendingInterrupt = attempt.result;
                    }
                    GraphRouting.addUnique(next, attempt.node);
                    continue;
                }
                for (String successor : routing.nextNodes(attempt.node, context, attempt.result)) {
                    GraphRouting.addUnique(next, successor);
                }
            }

            if (pendingInterrupt != null) {
                if (runId != null && store != null && !next.isEmpty()) {
                    try {
                        checkpoints.save(store, new Checkpoint(runId, next, context,
                                iterations - 1, pendingInterrupt.interrupt(), completed, routes, revision));
                    }
                    catch (CheckpointConflictException conflict) {
                        return lostTheRun(next.get(0), conflict, recorder);
                    }
                }
                String reason = pendingInterrupt.interrupt().reason();
                recorder.complete("interrupted at " + next.get(0) + ": " + reason);
                dispatcher.notifyGraphComplete(pendingInterrupt);
                return pendingInterrupt;
            }

            if (runId != null && store != null) {
                try {
                    if (!next.isEmpty()) {
                        revision = checkpoints.save(store, new Checkpoint(runId, next, context, iterations,
                                null, completed, routes, revision)).revision();
                    }
                    else {
                        checkpoints.delete(store, runId, revision);
                    }
                }
                catch (CheckpointConflictException conflict) {
                    return lostTheRun(next.isEmpty() ? head : next.get(0), conflict, recorder);
                }
            }

            for (NodeAttempt attempt : ran) {
                for (String successor : routing.nextNodes(attempt.node, context, attempt.result)) {
                    recorder.transition(attempt.node, successor);
                    dispatcher.notifyTransition(attempt.node, successor);
                }
            }
            frontier = next;
        }

        AgentResult finalResult = lastResult != null ? lastResult : AgentResult.ofText(null);
        recorder.complete("completed");
        dispatcher.notifyGraphComplete(finalResult);
        return finalResult;
    }

    /**
     * Runs one wave: inline when it holds a single node, on a bounded pool
     * otherwise. Parallel branches are waited for until the deadline of the
     * run and no longer: those still running are then cancelled, which
     * interrupts their thread. A node that ignores the interruption keeps
     * running, but nothing it returns is used. A node running alone stays on
     * the caller's thread and is not interrupted: the deadline is checked when
     * it returns.
     */
    private List<NodeAttempt> runWave(List<String> frontier, AgentContext context, RunRecorder recorder,
                                      @Nullable Long deadlineNanos) {
        if (frontier.size() == 1) {
            return List.of(attemptNode(frontier.get(0), context, recorder));
        }
        int threads = Math.min(maxConcurrency, frontier.size());
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<NodeAttempt>> futures = new ArrayList<>(frontier.size());
            for (String node : frontier) {
                futures.add(pool.submit(() -> attemptNode(node, context, recorder)));
            }
            List<NodeAttempt> attempts = new ArrayList<>(frontier.size());
            for (int i = 0; i < futures.size(); i++) {
                String node = frontier.get(i);
                try {
                    attempts.add(deadlineNanos == null
                            ? futures.get(i).get()
                            : futures.get(i).get(Math.max(0L, deadlineNanos - System.nanoTime()),
                                    java.util.concurrent.TimeUnit.NANOSECONDS));
                }
                catch (java.util.concurrent.ExecutionException ex) {
                    attempts.add(failedAttempt(node, ex.getCause() != null ? ex.getCause() : ex));
                }
                catch (java.util.concurrent.TimeoutException ex) {
                    settleUnfinished(frontier, futures, i, attempts, unfinished ->
                            new java.util.concurrent.TimeoutException(
                                    "Graph exceeded timeout while running node '" + unfinished + "'"));
                    break;
                }
                catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    settleUnfinished(frontier, futures, i, attempts, unfinished -> ex);
                    break;
                }
            }
            return attempts;
        }
        finally {
            pool.shutdownNow();
        }
    }

    /**
     * Stops waiting for the branches from {@code from} on: one that already
     * finished keeps its result, the others are cancelled and reported failed
     * with the cause that ended the wait.
     */
    private void settleUnfinished(List<String> frontier, List<java.util.concurrent.Future<NodeAttempt>> futures,
                                  int from, List<NodeAttempt> attempts,
                                  java.util.function.Function<String, Throwable> cause) {
        for (int j = from; j < futures.size(); j++) {
            String node = frontier.get(j);
            java.util.concurrent.Future<NodeAttempt> future = futures.get(j);
            if (future.isDone() && !future.isCancelled()) {
                try {
                    attempts.add(future.get());
                    continue;
                }
                catch (java.util.concurrent.ExecutionException ex) {
                    attempts.add(failedAttempt(node, ex.getCause() != null ? ex.getCause() : ex));
                    continue;
                }
                catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            future.cancel(true);
            attempts.add(failedAttempt(node, cause.apply(node)));
        }
    }

    private static NodeAttempt failedAttempt(String node, Throwable cause) {
        return new NodeAttempt(node, AgentResult.failed(AgentError.of(node, cause)), false);
    }

    /** Runs a single node: approval gate, retries, budget, state policy, listeners. */
    private NodeAttempt attemptNode(String nodeName, AgentContext context, RunRecorder recorder) {
        Node node = nodes.get(nodeName);
        recorder.enter(nodeName);
        dispatcher.notifyEnter(nodeName, context);

        AgentResult approvalInterrupt = gateApproval(nodeName, context);
        if (approvalInterrupt != null) {
            recorder.approvalRequired(nodeName, approvalInterrupt.interrupt().reason());
            dispatcher.notifyApprovalRequired((ApprovalRequest) approvalInterrupt.interrupt().payload());
            dispatcher.notifyExit(nodeName, approvalInterrupt, 0L);
            return new NodeAttempt(nodeName, approvalInterrupt, true);
        }

        NodeOutcome outcome = enforceStatePolicy(nodeName, nodeRunner.execute(node, context));
        recorder.exit(nodeName, outcome.durationNanos());
        dispatcher.notifyToolCalls(nodeName, outcome.result());
        dispatcher.notifyExit(nodeName, outcome.result(), outcome.durationNanos());

        if (outcome.result().hasError()) {
            AgentError err = outcome.result().error();
            if (err != null && err.cause() instanceof StatePolicyViolation spv) {
                recorder.stateDenied(nodeName, spv.reason());
            }
            else {
                recorder.error(nodeName, errorMessage(err));
            }
            dispatcher.notifyError(nodeName, err);
        }
        return new NodeAttempt(nodeName, outcome.result(), false);
    }

    /**
     * Applies the results of a wave to the fork context. Two branches writing
     * different values to the same key is a {@link StateConflictException}:
     * the run fails rather than depending on which branch finished first.
     */
    private AgentContext mergeWave(AgentContext forked, List<NodeAttempt> attempts) {
        if (attempts.size() > 1) {
            Map<io.github.datallmhub.agentflow4j.core.StateKey<?>, String> writers = new LinkedHashMap<>();
            Map<io.github.datallmhub.agentflow4j.core.StateKey<?>, Object> values = new LinkedHashMap<>();
            for (NodeAttempt attempt : attempts) {
                for (Map.Entry<io.github.datallmhub.agentflow4j.core.StateKey<?>, Object> entry
                        : attempt.result.stateUpdates().entrySet()) {
                    String previous = writers.putIfAbsent(entry.getKey(), attempt.node);
                    Object seen = values.putIfAbsent(entry.getKey(), entry.getValue());
                    if (previous != null && !Objects.equals(seen, entry.getValue())) {
                        throw new StateConflictException(entry.getKey(), previous, attempt.node);
                    }
                }
            }
        }
        AgentContext merged = forked;
        for (NodeAttempt attempt : attempts) {
            if (!attempt.result.hasError()) {
                merged = merged.applyResult(attempt.result);
            }
        }
        return merged;
    }

    private record NodeAttempt(String node, AgentResult result, boolean approvalRequired) {}

    private static String errorMessage(@Nullable AgentError error) {
        if (error == null) {
            return "error";
        }
        Throwable cause = error.cause();
        if (cause == null) {
            return "error";
        }
        String msg = cause.getMessage();
        return msg != null ? msg : cause.getClass().getSimpleName();
    }

    /**
     * Returns the recorded execution log for {@code runId}, or an empty list
     * when no {@link RunLogStore} is configured or the run is unknown.
     */
    public List<AgentRunEvent> runLog(String runId) {
        Objects.requireNonNull(runId, "runId");
        return runLogStore == null ? List.of() : runLogStore.events(runId);
    }

    public Flux<AgentEvent> invokeStream(AgentContext initial) {
        return invokeStream(initial, RunOptions.defaults());
    }

    /**
     * Streaming counterpart of {@link #invoke(AgentContext, RunOptions)}: the
     * same governance applies, and a run started with a
     * {@link RunOptions#runId() runId} can be continued via
     * {@link #resume(String, ResumeOptions)} after an interrupt.
     */
    public Flux<AgentEvent> invokeStream(AgentContext initial, RunOptions options) {
        Objects.requireNonNull(initial, "initial");
        Objects.requireNonNull(options, "options");
        return stream(initial, options);
    }

    private Flux<AgentEvent> stream(AgentContext initial, RunOptions options) {
        // Flux.create runs the imperative loop (including toIterable() inside tryStream)
        // on the subscriber's thread. subscribeOn(boundedElastic) ensures that thread
        // is always blocking-capable, even when the caller is a Netty/WebFlux event loop.
        return Flux.<AgentEvent>create(sink -> {
            String runId = options.runId();
            Long deadlineNanos = deadline(options.timeout());
            CheckpointStore store = checkpointStore;
            RunRecorder recorder = recorderFor(runId);
            try {
                log.info("graph.start: graph={}", name);
                AgentContext context = withoutUnverifiedApprovals(initial);
                String currentNode = entryNode;
                // Streaming visits branches one after another: a single ordered
                // event stream cannot interleave concurrent nodes.
                List<String> queued = new ArrayList<>();
                AgentResult lastResult = null;
                String previousNode = null;
                int iterations = 0;
                long revision = 0L;
                if (runId != null && store != null) {
                    revision = checkpoints.start(store,
                            new Checkpoint(runId, entryNode, context, 0, null)).revision();
                }

                while (currentNode != null) {
                    if (deadlineNanos != null && System.nanoTime() > deadlineNanos) {
                        AgentError err = AgentError.of(currentNode,
                                new java.util.concurrent.TimeoutException(
                                        "Graph exceeded timeout before entering node '" + currentNode + "'"));
                        recorder.error(currentNode, "timeout");
                        dispatcher.notifyError(currentNode, err);
                        sink.next(AgentEvent.completed(AgentResult.failed(err)));
                        sink.complete();
                        return;
                    }
                    if (++iterations > maxIterations) {
                        AgentError err = AgentError.of(currentNode,
                                new IllegalStateException("Max iterations exceeded: " + maxIterations));
                        recorder.error(currentNode, "max iterations exceeded");
                        recorder.complete("failed at " + currentNode);
                        sink.next(AgentEvent.completed(AgentResult.failed(err)));
                        sink.complete();
                        return;
                    }

                    if (previousNode != null) {
                        recorder.transition(previousNode, currentNode);
                        sink.next(AgentEvent.transition(previousNode, currentNode));
                        dispatcher.notifyTransition(previousNode, currentNode);
                    }

                    Node node = nodes.get(currentNode);
                    recorder.enter(currentNode);
                    dispatcher.notifyEnter(currentNode, context);

                    AgentResult approvalInterrupt = gateApproval(currentNode, context);
                    if (approvalInterrupt != null) {
                        recorder.approvalRequired(currentNode, approvalInterrupt.interrupt().reason());
                        dispatcher.notifyApprovalRequired((ApprovalRequest) approvalInterrupt.interrupt().payload());
                        if (runId != null && store != null) {
                            checkpoints.save(store, new Checkpoint(runId, currentNode, context,
                                    iterations - 1, approvalInterrupt.interrupt()).withRevision(revision));
                        }
                        dispatcher.notifyExit(currentNode, approvalInterrupt, 0L);
                        recorder.complete("approval required at " + currentNode);
                        dispatcher.notifyGraphComplete(approvalInterrupt);
                        sink.next(AgentEvent.completed(approvalInterrupt));
                        sink.complete();
                        return;
                    }

                    NodeOutcome outcome = nodeRunner.stream(node, context, sink);
                    outcome = enforceStatePolicy(currentNode, outcome);
                    recorder.exit(currentNode, outcome.durationNanos());
                    dispatcher.notifyToolCalls(currentNode, outcome.result());
                    dispatcher.notifyExit(currentNode, outcome.result(), outcome.durationNanos());

                    if (outcome.result().hasError()) {
                        AgentError err = outcome.result().error();
                        if (err != null && err.cause() instanceof StatePolicyViolation spv) {
                            recorder.stateDenied(currentNode, spv.reason());
                        } else {
                            recorder.error(currentNode, errorMessage(err));
                        }
                        dispatcher.notifyError(currentNode, err);
                        if (errorPolicy == ErrorPolicy.FAIL_FAST) {
                            recorder.complete("failed at " + currentNode);
                            sink.next(AgentEvent.completed(outcome.result()));
                            sink.complete();
                            return;
                        }
                        lastResult = outcome.result();
                    }
                    else {
                        context = context.applyResult(outcome.result());
                        lastResult = outcome.result();
                    }

                    if (outcome.result().isInterrupted()) {
                        String reason = outcome.result().interrupt().reason();
                        if (reason.startsWith("budget.exceeded")) {
                            recorder.budgetExceeded(currentNode, reason);
                            dispatcher.notifyBudgetExceeded(currentNode, outcome.result().interrupt());
                        }
                        reportToolApprovalRequired(currentNode, outcome.result().interrupt(), recorder);
                        if (runId != null && store != null) {
                            checkpoints.save(store, new Checkpoint(runId, currentNode, context,
                                    iterations - 1, outcome.result().interrupt()).withRevision(revision));
                        }
                        recorder.complete("interrupted at " + currentNode + ": " + reason);
                        dispatcher.notifyGraphComplete(outcome.result());
                        sink.next(AgentEvent.completed(outcome.result()));
                        sink.complete();
                        return;
                    }

                    List<String> successors = routing.nextNodes(currentNode, context, lastResult);
                    for (String successor : successors) {
                        if (!queued.contains(successor)) {
                            queued.add(successor);
                        }
                    }
                    String next = queued.isEmpty() ? null : queued.remove(0);
                    if (runId != null && store != null) {
                        if (next != null) {
                            revision = checkpoints.save(store, new Checkpoint(runId, next, context,
                                    iterations, null).withRevision(revision)).revision();
                        }
                        else {
                            checkpoints.delete(store, runId, revision);
                        }
                    }

                    previousNode = currentNode;
                    currentNode = next;
                }

                AgentResult finalResult = lastResult != null ? lastResult : AgentResult.ofText(null);
                recorder.complete("completed");
                dispatcher.notifyGraphComplete(finalResult);
                sink.next(AgentEvent.completed(finalResult));
                sink.complete();
            }
            catch (Throwable t) {
                reactor.core.Exceptions.throwIfJvmFatal(t);
                sink.error(t);
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Consults the {@link ApprovalGate} before a node runs. Returns
     * {@code null} when execution may proceed, otherwise an interrupted
     * {@link AgentResult} that the caller resumes via
     * {@link #resume(String, ResumeOptions)}.
     */
    @Nullable
    private AgentResult gateApproval(String nodeName, AgentContext context) {
        if (approvalGate == ApprovalGate.NONE) {
            return null;
        }
        ApprovalGate.Decision decision = approvalGate.check(nodeName, context);
        if (!decision.requiresApproval()) {
            return null;
        }
        String reason = decision.reason() != null ? decision.reason()
                : "node '" + nodeName + "' requires human approval";
        log.info("graph.approval.required: graph={} node={} reason={}",
                name, nodeName, reason);
        ApprovalRequest request = new ApprovalRequest(nodeName, reason);
        InterruptRequest interrupt = new InterruptRequest(
                "approval.required:" + nodeName, request);
        return AgentResult.interrupted(interrupt);
    }

    /**
     * Runs the configured {@link StatePolicy} against the state updates a
     * node returned. If any update is denied, the outcome is replaced with
     * a failed {@link AgentResult} carrying a {@link StatePolicyViolation},
     * so the existing {@link ErrorPolicy} (FAIL_FAST /
     * SKIP_NODE) decides what to do next.
     */
    private NodeOutcome enforceStatePolicy(String nodeName, NodeOutcome outcome) {
        if (outcome.result().hasError()) {
            return outcome;
        }
        if (approvalVerifier != null) {
            for (io.github.datallmhub.agentflow4j.core.StateKey<?> marker
                    : List.of(ApprovalGate.APPROVED_KEY, ToolPolicy.APPROVED_TOOLS_KEY)) {
                if (outcome.result().stateUpdates().containsKey(marker)) {
                    String reason = "an approval is given through resume, not written by a node";
                    log.warn("graph.state.deny: graph={} node={} key={} reason={}",
                            name, nodeName, marker.name(), reason);
                    return new NodeOutcome(
                            AgentResult.failed(AgentError.of(nodeName, new StatePolicyViolation(marker,
                                    outcome.result().stateUpdates().get(marker), reason))),
                            outcome.durationNanos());
                }
            }
        }
        if (statePolicy == StatePolicy.ALLOW_ALL) {
            return outcome;
        }
        for (Map.Entry<io.github.datallmhub.agentflow4j.core.StateKey<?>, Object> entry
                : outcome.result().stateUpdates().entrySet()) {
            io.github.datallmhub.agentflow4j.core.StateKey<?> key = entry.getKey();
            StatePolicy.Decision decision = statePolicy.check(key, entry.getValue());
            if (decision.denied()) {
                String reason = decision.reason() != null ? decision.reason() : "denied";
                StatePolicyViolation violation =
                        new StatePolicyViolation(key, entry.getValue(), reason);
                log.warn("graph.state.deny: graph={} node={} key={} reason={}",
                        name, nodeName, key.name(), reason);
                return new NodeOutcome(
                        AgentResult.failed(AgentError.of(nodeName, violation)),
                        outcome.durationNanos());
            }
        }
        return outcome;
    }

    /** A tool held back by a {@link ToolPolicy} is reported like a node held back by a gate. */
    private void reportToolApprovalRequired(String node, InterruptRequest interrupt, RunRecorder recorder) {
        if (!(interrupt.payload() instanceof ToolApprovalRequest request)) {
            return;
        }
        String reason = "tool '" + request.toolName() + "' requires approval: " + request.reason();
        log.info("graph.approval.required: graph={} node={} tool={}", name, node, request.toolName());
        recorder.approvalRequired(node, reason);
        dispatcher.notifyApprovalRequired(new ApprovalRequest(node, reason));
    }

    /** Another caller took this run over: stop here instead of advancing it a second time. */
    private AgentResult lostTheRun(String node, CheckpointConflictException conflict, RunRecorder recorder) {
        log.warn("graph.checkpoint.conflict: graph={} node={}", name, node);
        AgentError err = AgentError.of(node, conflict);
        recorder.error(node, conflict.getMessage());
        dispatcher.notifyError(node, err);
        AgentResult failed = AgentResult.failed(err);
        recorder.complete("failed at " + node);
        dispatcher.notifyGraphComplete(failed);
        return failed;
    }

    public static final class Builder {
        private String name = "agent-graph";
        private final Map<String, Node> nodes = new LinkedHashMap<>();
        private final List<Edge> edges = new ArrayList<>();
        private String entryNode;
        private ErrorPolicy errorPolicy = ErrorPolicy.FAIL_FAST;
        @Nullable private RetryPolicy retryPolicy;
        private BudgetPolicy budgetPolicy = BudgetPolicy.NOOP;
        private StatePolicy statePolicy = StatePolicy.ALLOW_ALL;
        private ApprovalGate approvalGate = ApprovalGate.NONE;
        private int maxIterations = 25;
        private int maxConcurrency = 4;
        private final Map<String, String> rejectionRoutes = new LinkedHashMap<>();
        private final List<AgentListener> listeners = new ArrayList<>();
        @Nullable
        private CheckpointStore checkpointStore;
        @Nullable
        private RunLogStore runLogStore;
        private boolean exclusiveResume;
        @Nullable
        private ApprovalVerifier approvalVerifier;

        public Builder name(String name) {
            this.name = Objects.requireNonNull(name, "name");
            return this;
        }

        public Builder addNode(String name, Agent agent) {
            return addNode(Node.of(name, agent));
        }

        public Builder addNode(String name, Agent agent, RetryPolicy nodeRetryPolicy) {
            return addNode(Node.of(name, agent,
                    Objects.requireNonNull(nodeRetryPolicy, "nodeRetryPolicy")));
        }

        public Builder addNode(String name, Agent agent,
                               @Nullable RetryPolicy nodeRetryPolicy,
                               @Nullable CircuitBreakerPolicy circuitBreaker) {
            return addNode(Node.of(name, agent, nodeRetryPolicy, circuitBreaker));
        }

        public Builder addNode(Node node) {
            Objects.requireNonNull(node, "node");
            if (nodes.putIfAbsent(node.name(), node) != null) {
                throw new IllegalStateException("Duplicate node: " + node.name());
            }
            if (entryNode == null) {
                entryNode = node.name();
            }
            return this;
        }

        public Builder entryNode(String name) {
            this.entryNode = Objects.requireNonNull(name, "entryNode");
            return this;
        }

        public Builder addEdge(String from, String to) {
            edges.add(Edge.direct(from, to));
            return this;
        }

        public Builder addEdge(Edge edge) {
            edges.add(Objects.requireNonNull(edge, "edge"));
            return this;
        }

        public Builder errorPolicy(ErrorPolicy policy) {
            this.errorPolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        public Builder retryPolicy(RetryPolicy policy) {
            this.retryPolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        public Builder budgetPolicy(BudgetPolicy policy) {
            this.budgetPolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        public Builder statePolicy(StatePolicy policy) {
            this.statePolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        public Builder approvalGate(ApprovalGate gate) {
            this.approvalGate = Objects.requireNonNull(gate, "gate");
            return this;
        }

        /**
         * Has every approval checked before {@code resume} applies it, and
         * makes {@code resume} the only way to approve: see
         * {@link ApprovalVerifier}.
         */
        @io.github.datallmhub.agentflow4j.core.Experimental
        public Builder approvalVerifier(ApprovalVerifier verifier) {
            this.approvalVerifier = Objects.requireNonNull(verifier, "verifier");
            return this;
        }

        public Builder runLog(RunLogStore store) {
            this.runLogStore = Objects.requireNonNull(store, "store");
            return this;
        }

        public Builder maxIterations(int max) {
            if (max <= 0) {
                throw new IllegalArgumentException("maxIterations must be > 0");
            }
            this.maxIterations = max;
            return this;
        }

        /**
         * Where the run continues when {@code gatedNode} is rejected through
         * {@link ResumeOptions#ofRejection(String, String)}. Without a route,
         * a rejection ends the run.
         */
        public Builder onRejection(String gatedNode, String targetNode) {
            rejectionRoutes.put(Objects.requireNonNull(gatedNode, "gatedNode"),
                    Objects.requireNonNull(targetNode, "targetNode"));
            return this;
        }

        /** Upper bound on the nodes of one frontier running at the same time. */
        public Builder maxConcurrency(int max) {
            if (max <= 0) {
                throw new IllegalArgumentException("maxConcurrency must be > 0");
            }
            this.maxConcurrency = max;
            return this;
        }

        public Builder listener(AgentListener listener) {
            listeners.add(Objects.requireNonNull(listener, "listener"));
            return this;
        }

        public Builder checkpointStore(CheckpointStore store) {
            this.checkpointStore = Objects.requireNonNull(store, "store");
            return this;
        }

        /**
         * Lets one caller at a time resume a run. Without it, two calls to
         * {@link AgentGraph#resume(String, ResumeOptions)} for the same paused
         * run, a double click on an approval for instance, each run the node.
         * With it, the first call claims the run and the other fails before
         * any node runs.
         *
         * <p>The price: a run that stopped while it was executing, after a
         * crash or a failed node, is no longer rerun silently. Resuming it
         * fails with {@link RunInDoubtException} until the caller passes
         * {@link ResumeOptions#takingOver()}.
         *
         * <p>How strict the claim is depends on
         * {@link CheckpointStore#saveIfUnchanged(Checkpoint)} of the store.
         */
        @io.github.datallmhub.agentflow4j.core.Experimental
        public Builder exclusiveResume(boolean exclusive) {
            this.exclusiveResume = exclusive;
            return this;
        }

        public AgentGraph build() {
            return new AgentGraph(this);
        }
    }
}
