package io.github.datallmhub.agentflow4j.squad;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.datallmhub.agentflow4j.graph.ToolApprovalRequiredException;
import io.github.datallmhub.agentflow4j.graph.ToolPolicy;
import io.github.datallmhub.agentflow4j.graph.ToolPolicyViolation;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.util.json.JsonParser;

/**
 * Wraps a Spring AI {@link ToolCallback} and consults a {@link ToolPolicy}
 * before invoking it. A denied call throws a {@link ToolExecutionException}
 * whose cause is the {@link ToolPolicyViolation}: Spring AI hands that back
 * to the model as the tool result, so the model learns the call was refused
 * and can answer accordingly, while the delegate is never invoked.
 *
 * <p>A call the policy holds back for an approval throws a
 * {@link ToolApprovalRequiredException} instead, unless the tool was approved
 * for this run. That exception is not a tool failure: it is not handed to the
 * model, it ends the turn.
 *
 * <p>Stacked with {@link RecordingToolCallback}, the order is
 * {@code Recording(Policy(real))} so denied attempts are captured by the
 * audit trail as failed tool calls.
 */
final class PolicyToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final ToolPolicy policy;
    private final Set<String> approvedTools;

    PolicyToolCallback(ToolCallback delegate, ToolPolicy policy) {
        this(delegate, policy, Set.of());
    }

    PolicyToolCallback(ToolCallback delegate, ToolPolicy policy, Set<String> approvedTools) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.approvedTools = Set.copyOf(approvedTools);
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        return enforce(toolInput, null);
    }

    @Override
    public String call(String toolInput, @Nullable ToolContext toolContext) {
        return enforce(toolInput, toolContext);
    }

    private String enforce(String toolInput, @Nullable ToolContext toolContext) {
        String name = delegate.getToolDefinition().name();
        String raw = toolInput == null ? "" : toolInput;
        Map<String, Object> arguments = parseArgs(raw);
        ToolPolicy.Decision decision = policy.check(name, arguments);
        if (decision.requiresApproval()) {
            if (!approvedTools.contains(name)) {
                throw new ToolApprovalRequiredException(name, arguments,
                        decision.reason() != null ? decision.reason() : "approval required");
            }
        }
        else if (decision.denied()) {
            throw new PolicyDenial(delegate.getToolDefinition(), new ToolPolicyViolation(name, arguments,
                    decision.reason() != null ? decision.reason() : "denied"));
        }
        return toolContext == null
                ? delegate.call(raw)
                : delegate.call(raw, toolContext);
    }

    private static Map<String, Object> parseArgs(String input) {
        if (input.isBlank()) {
            return Map.of();
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = JsonParser.fromJson(input, Map.class);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            return Map.of("_raw", input);
        }
    }

    /** Surfaces the violation's own message, which is what the model reads. */
    static final class PolicyDenial extends ToolExecutionException {

        PolicyDenial(ToolDefinition tool, ToolPolicyViolation violation) {
            super(tool, violation);
        }

        @Override
        public String getMessage() {
            return getCause().getMessage();
        }
    }
}
