package io.github.datallmhub.agentflow4j.graph;

import java.util.List;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentError;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.InterruptRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tells the {@link AgentListener}s of a graph what happens in a run. A
 * listener that throws is logged and skipped: it never fails the run.
 */
final class ListenerDispatcher {

    // Same category as before these calls left AgentGraph, so existing log filters keep matching.
    private static final Logger log = LoggerFactory.getLogger(AgentGraph.class);

    private final String name;
    private final List<AgentListener> listeners;

    ListenerDispatcher(String name, List<AgentListener> listeners) {
        this.name = name;
        this.listeners = List.copyOf(listeners);
    }

    void notifyCheckpoint(Checkpoint checkpoint) {
        for (AgentListener l : listeners) {
            try { l.onCheckpoint(name, checkpoint); }
            catch (Exception e) { log.warn("Listener failed on checkpoint", e); }
        }
    }

    void notifyToolCalls(String node, AgentResult result) {
        for (io.github.datallmhub.agentflow4j.core.ToolCallRecord call : result.toolCalls()) {
            for (AgentListener l : listeners) {
                try { l.onToolCall(name, node, call); }
                catch (Exception e) { log.warn("Listener failed on tool call", e); }
            }
        }
    }

    void notifyApprovalRequired(ApprovalRequest request) {
        for (AgentListener l : listeners) {
            try { l.onApprovalRequired(name, request); }
            catch (Exception e) { log.warn("Listener failed on approval required", e); }
        }
    }

    void notifyApprovalGranted(ApprovalGrant grant) {
        for (AgentListener l : listeners) {
            try { l.onApprovalGranted(name, grant); }
            catch (Exception e) { log.warn("Listener failed on approval granted", e); }
        }
    }

    void notifyBudgetExceeded(String node, InterruptRequest interrupt) {
        for (AgentListener l : listeners) {
            try { l.onBudgetExceeded(name, node, interrupt); }
            catch (Exception e) { log.warn("Listener failed on budget exceeded", e); }
        }
    }

    void notifyEnter(String node, AgentContext context) {
        for (AgentListener l : listeners) {
            try { l.onNodeEnter(name, node, context); }
            catch (Exception e) { log.warn("Listener failed on enter", e); }
        }
    }

    void notifyExit(String node, AgentResult result, long duration) {
        for (AgentListener l : listeners) {
            try { l.onNodeExit(name, node, result, duration); }
            catch (Exception e) { log.warn("Listener failed on exit", e); }
        }
    }

    void notifyError(String node, AgentError error) {
        log.error("graph.error: graph={} node={}", name, node, error.cause());
        for (AgentListener l : listeners) {
            try { l.onNodeError(name, node, error); }
            catch (Exception e) { log.warn("Listener failed on error", e); }
        }
    }

    void notifyTransition(String from, String to) {
        log.info("graph.transition: graph={} from={} to={}", name, from, to);
        for (AgentListener l : listeners) {
            try { l.onTransition(name, from, to); }
            catch (Exception e) { log.warn("Listener failed on transition", e); }
        }
    }

    void notifyGraphComplete(AgentResult result) {
        for (AgentListener l : listeners) {
            try { l.onGraphComplete(name, result); }
            catch (Exception e) { log.warn("Listener failed on graph complete", e); }
        }
    }
}
