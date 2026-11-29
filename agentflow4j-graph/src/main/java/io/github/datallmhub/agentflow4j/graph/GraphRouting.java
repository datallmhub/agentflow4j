package io.github.datallmhub.agentflow4j.graph;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import org.jspecify.annotations.Nullable;

/** Where the edges of a graph lead from a node, and which nodes a join waits for. */
final class GraphRouting {

    private final Set<String> nodeNames;
    private final List<Edge> edges;
    private final Map<String, Set<String>> predecessors;

    GraphRouting(Set<String> nodeNames, List<Edge> edges) {
        this.nodeNames = Set.copyOf(nodeNames);
        this.edges = List.copyOf(edges);
        Map<String, Set<String>> incoming = new LinkedHashMap<>();
        for (Edge edge : this.edges) {
            if (!edge.from().equals(edge.to())) {
                incoming.computeIfAbsent(edge.to(), k -> new LinkedHashSet<>()).add(edge.from());
            }
        }
        this.predecessors = Map.copyOf(incoming);
    }

    /**
     * Resolves the successors of {@code from}, applying edges in declaration
     * order with the following priority:
     *
     * <ol>
     *   <li>{@link Edge.OnResult}: tested first, and the first match wins alone.
     *       Useful for routing on a node's output.</li>
     *   <li>{@link Edge.Conditional}: tested next, and the first match wins
     *       alone. Useful for routing on accumulated state.</li>
     *   <li>{@link Edge.Direct}: the fallback when no predicate fired.
     *       <b>Every</b> direct edge is taken, so several direct edges out of
     *       one node are independent branches that run in parallel and join on
     *       the nodes they lead to.</li>
     * </ol>
     *
     * <p>If you declare both an {@code OnResult} and a {@code Direct} edge from
     * the same node, the {@code OnResult} wins when its predicate is
     * {@code true}; the direct edges are only taken when it is {@code false}.
     */
    List<String> nextNodes(String from, AgentContext context, AgentResult lastResult) {
        List<String> directs = new ArrayList<>();
        for (Edge edge : edges) {
            if (!edge.from().equals(from)) {
                continue;
            }
            if (edge instanceof Edge.OnResult onResult
                    && lastResult != null
                    && onResult.matches(context, lastResult)) {
                return List.of(onResult.to());
            }
            if (edge instanceof Edge.Conditional cond && cond.matches(context)) {
                return List.of(cond.to());
            }
            if (edge instanceof Edge.Direct direct) {
                addUnique(directs, direct.to());
            }
        }
        return List.copyOf(directs);
    }

    /**
     * The target an {@link Edge.OnResult} chooses for this result, or
     * {@code null} when another kind of edge decides where {@code from} leads.
     */
    @Nullable
    String resultRouteOf(String from, AgentContext context, AgentResult result) {
        for (Edge edge : edges) {
            if (!edge.from().equals(from)) {
                continue;
            }
            if (edge instanceof Edge.OnResult onResult && onResult.matches(context, result)) {
                return onResult.to();
            }
            if (edge instanceof Edge.Conditional cond && cond.matches(context)) {
                return null;
            }
        }
        return null;
    }

    /**
     * A skipped node takes the result-based transition it took when it ran:
     * its result is no longer there for an {@link Edge.OnResult} to test.
     */
    List<String> successorsOfSkipped(String node, AgentContext context, Map<String, String> routes) {
        String recorded = routes.get(node);
        if (recorded != null && nodeNames.contains(recorded)) {
            return List.of(recorded);
        }
        return nextNodes(node, context, null);
    }

    /** True when another node of {@code frontier} leads into {@code node}. */
    boolean waitsForFrontier(String node, List<String> frontier) {
        Set<String> incoming = predecessors.get(node);
        if (incoming == null) {
            return false;
        }
        for (String other : frontier) {
            if (!other.equals(node) && incoming.contains(other)) {
                return true;
            }
        }
        return false;
    }

    static void addUnique(List<String> target, String node) {
        if (!target.contains(node)) {
            target.add(node);
        }
    }
}
