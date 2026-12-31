package io.github.datallmhub.agentflow4j.core;

import java.util.Map;
import java.util.Objects;

public sealed interface AgentEvent {

    record Token(String chunk) implements AgentEvent {}

    record ToolCallStart(String toolName, Map<String, Object> arguments) implements AgentEvent {
        public ToolCallStart {
            arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
        }
    }

    record ToolCallEnd(ToolCallRecord record) implements AgentEvent {}

    record NodeTransition(String from, String to) implements AgentEvent {}

    record Completed(AgentResult result) implements AgentEvent {}

    /**
     * An event of {@code node} while it runs next to other nodes of the same
     * parallel wave. The events of one node keep their order; those of
     * different nodes may interleave. A node that runs alone emits its events
     * unwrapped.
     */
    record Scoped(String node, AgentEvent event) implements AgentEvent {
        public Scoped {
            Objects.requireNonNull(node, "node");
            Objects.requireNonNull(event, "event");
        }
    }

    static Completed completed(AgentResult result) {
        return new Completed(result);
    }

    static Token token(String chunk) {
        return new Token(chunk);
    }

    static NodeTransition transition(String from, String to) {
        return new NodeTransition(from, to);
    }
}
