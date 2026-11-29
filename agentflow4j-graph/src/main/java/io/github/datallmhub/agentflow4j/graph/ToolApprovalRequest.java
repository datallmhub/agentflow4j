package io.github.datallmhub.agentflow4j.graph;

import java.util.Map;
import java.util.Objects;

import io.github.datallmhub.agentflow4j.core.Experimental;

/**
 * Payload of the interrupt raised when a {@link ToolPolicy} asks for an
 * approval before a tool runs. An integration shows the tool, its arguments
 * and the reason to an operator, then continues the run with
 * {@link ResumeOptions#ofToolApproval(String)}.
 */
@Experimental
public record ToolApprovalRequest(String toolName, Map<String, Object> arguments, String reason) {

    public ToolApprovalRequest {
        Objects.requireNonNull(toolName, "toolName");
        arguments = arguments == null ? Map.of() : java.util.Collections.unmodifiableMap(
                new java.util.LinkedHashMap<>(arguments));
        Objects.requireNonNull(reason, "reason");
    }

    /** The reason an interrupt for {@code toolName} carries. */
    public static String interruptReason(String toolName) {
        return INTERRUPT_PREFIX + toolName;
    }

    /** How the reason of such an interrupt starts. */
    public static final String INTERRUPT_PREFIX = "tool.approval.required:";
}
