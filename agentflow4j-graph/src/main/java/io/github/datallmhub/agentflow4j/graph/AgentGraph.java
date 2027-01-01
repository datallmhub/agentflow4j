package io.github.datallmhub.agentflow4j.graph;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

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
import reactor.core.publisher.FluxSink;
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
        return start(initial, options, null);
    }

    /** Starts a run from the entry node; with a {@code sink}, its events are streamed there. */
    private AgentResult start(AgentContext initial, RunOptions options, @Nullable FluxSink<AgentEvent> sink) {
        String runId = options.runId();
        AgentContext start = withoutUnverifiedApprovals(initial);
        long revision = 0L;
        if (runId != null && checkpointStore != null) {
            revision = checkpoints.start(checkpointStore,
                    new Checkpoint(runId, entryNode, start, 0, null)).revision();
        }
        return run(start, List.of(entryNode), 0, runId, deadline(options.timeout()),
                Set.of(), Map.of(), revision, recorderFor(runId), sink);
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
                cp.revision(), recorder, null);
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
     *
     * <p>With a {@code sink}, the run is streamed: a node alone on its
     * frontier emits its events as they are, a node that shares it emits
     * theirs wrapped in {@link AgentEvent.Scoped}, and the transitions out of
     * a wave are emitted before the next wave starts.
     */
    private AgentResult run(AgentContext context, List<String> startFrontier,
                            int startIterations, @Nullable String runId,
                            @Nullable Long deadlineNanos, Set<String> alreadyCompleted,
                            Map<String, String> startRoutes, long startRevision, RunRecorder recorder,
                            @Nullable FluxSink<AgentEvent> sink) {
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
        // Emitted when the next wave starts, so a run that stops before it emits none.
        List<AgentEvent> transitions = new ArrayList<>();

        while (!frontier.isEmpty()) {
            String head = frontier.get(0);
            // A subscriber that cancels from its own onNext does not interrupt this thread.
            if (Thread.currentThread().isInterrupted() || (sink != null && sink.isCancelled())) {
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
            if (sink != null) {
                transitions.forEach(sink::next);
                transitions.clear();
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
                    : runWave(toRun, context, recorder, deadlineNanos, sink, frontier.size() > 1);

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
                    transitions.add(AgentEvent.transition(attempt.node, successor));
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
     *
     * <p>When streamed, a node that shares its frontier with others emits its
     * events wrapped in {@link AgentEvent.Scoped}. The branches hand their
     * events to the caller's thread, which alone emits them, until the wave has
     * settled: a cancelled branch that keeps running emits nothing more, and
     * the subscriber never runs on a branch thread the wave may interrupt.
     */
    private List<NodeAttempt> runWave(List<String> frontier, AgentContext context, RunRecorder recorder,
                                      @Nullable Long deadlineNanos, @Nullable FluxSink<AgentEvent> sink,
                                      boolean shared) {
        if (frontier.size() == 1) {
            String node = frontier.get(0);
            Consumer<AgentEvent> events = sink == null ? null
                    : shared ? event -> sink.next(new AgentEvent.Scoped(node, event)) : sink::next;
            return List.of(attemptNode(node, context, recorder, events));
        }
        int threads = Math.min(maxConcurrency, frontier.size());
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.BlockingQueue<BranchEvent> queue =
                sink == null ? null : new java.util.concurrent.LinkedBlockingQueue<>();
        try {
            List<java.util.concurrent.Future<NodeAttempt>> futures = new ArrayList<>(frontier.size());
            for (String node : frontier) {
                if (queue == null) {
                    futures.add(pool.submit(() -> attemptNode(node, context, recorder, null)));
                    continue;
                }
                futures.add(pool.submit(() -> {
                    try {
                        return attemptNode(node, context, recorder, event -> queue.add(new BranchEvent(node, event)));
                    }
                    finally {
                        queue.add(new BranchEvent(node, null));
                    }
                }));
            }
            if (queue != null) {
                forwardBranchEvents(queue, frontier.size(), sink, deadlineNanos);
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
            if (queue != null) {
                // A branch that finished between the deadline and the settling keeps its
                // result, so its last events are emitted too; a cancelled one's are dropped.
                List<BranchEvent> late = new ArrayList<>();
                queue.drainTo(late);
                for (BranchEvent event : late) {
                    java.util.concurrent.Future<NodeAttempt> future = futures.get(frontier.indexOf(event.node()));
                    if (event.event() != null && future.isDone() && !future.isCancelled()) {
                        sink.next(new AgentEvent.Scoped(event.node(), event.event()));
                    }
                }
            }
            return attempts;
        }
        finally {
            pool.shutdownNow();
        }
    }

    /** An event of a branch, or with no event, the sign that the branch has finished. */
    private record BranchEvent(String node, @Nullable AgentEvent event) {}

    /**
     * Emits the events of the branches of a wave, on the caller's thread,
     * until every branch has finished, the deadline has passed, the caller
     * is interrupted or the subscriber has cancelled.
     */
    private static void forwardBranchEvents(java.util.concurrent.BlockingQueue<BranchEvent> queue, int branches,
                                            FluxSink<AgentEvent> sink, @Nullable Long deadlineNanos) {
        int running = branches;
        try {
            while (running > 0) {
                BranchEvent next = deadlineNanos == null ? queue.take()
                        : queue.poll(deadlineNanos - System.nanoTime(), java.util.concurrent.TimeUnit.NANOSECONDS);
                if (next == null) {
                    return;
                }
                if (next.event() == null) {
                    running--;
                }
                else {
                    sink.next(new AgentEvent.Scoped(next.node(), next.event()));
                    if (sink.isCancelled()) {
                        // Cancelled from onNext, on this thread: settle the wave as if interrupted.
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
        catch (InterruptedException ex) {
            // The wave is settled by the caller, which sees the interruption.
            Thread.currentThread().interrupt();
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

    /**
     * Runs a single node: approval gate, retries, budget, state policy, listeners.
     * With {@code events}, the node is streamed and its events go there.
     */
    private NodeAttempt attemptNode(String nodeName, AgentContext context, RunRecorder recorder,
                                    @Nullable Consumer<AgentEvent> events) {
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

        NodeOutcome outcome = enforceStatePolicy(nodeName, events == null
                ? nodeRunner.execute(node, context)
                : nodeRunner.stream(node, context, events));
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
            try {
                AgentResult result = start(initial, options, sink);
                sink.next(AgentEvent.completed(result));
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
