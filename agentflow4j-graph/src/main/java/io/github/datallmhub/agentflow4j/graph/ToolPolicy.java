package io.github.datallmhub.agentflow4j.graph;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;

import io.github.datallmhub.agentflow4j.core.Experimental;
import io.github.datallmhub.agentflow4j.core.StateKey;
import org.jspecify.annotations.Nullable;

/**
 * Allow / deny gate evaluated <em>before</em> a tool is executed. Implementations
 * are pure functions of {@code (toolName, arguments)} so they can be unit-tested
 * without booting Spring AI.
 *
 * <p>A denied call surfaces as a {@code ToolPolicyViolation} thrown from the
 * wrapping {@code ToolCallback}, which Spring AI records as a tool failure that
 * the model can react to (retry, skip, escalate).
 *
 * <p>A policy can also ask for a human approval before a call, with
 * {@link Decision#requireApproval(String)}: the tool does not run, the run
 * pauses, and it continues once the tool is approved through
 * {@link ResumeOptions#ofToolApproval(String)}.
 *
 * <p>This SPI is intentionally narrow. It does not modify arguments, sandbox
 * execution, or change the result — use a downstream policy (state, budget,
 * approval) for those concerns.
 */
@FunctionalInterface
public interface ToolPolicy {

    Decision check(String toolName, Map<String, Object> arguments);

    /** Every call allowed. Useful as a default and in tests. */
    ToolPolicy ALLOW_ALL = (name, args) -> Decision.allow();

    /** Every call denied. Useful for locking an agent down by mistake. */
    ToolPolicy DENY_ALL = (name, args) -> Decision.deny("DENY_ALL policy");

    /** State key carrying the names of the tools approved for the run. */
    @Experimental
    @SuppressWarnings("unchecked")
    StateKey<Set<String>> APPROVED_TOOLS_KEY =
            (StateKey<Set<String>>) (StateKey<?>) StateKey.of("__tool.approval.granted", Set.class);

    /**
     * Ask for an approval before any of the listed tools runs; allow
     * everything else. Once a tool is approved for the run, it runs without a
     * second prompt.
     */
    @Experimental
    static ToolPolicy requireApprovalFor(String... tools) {
        Set<String> set = new HashSet<>(Arrays.asList(Objects.requireNonNull(tools, "tools")));
        return (name, args) -> set.contains(name)
                ? Decision.requireApproval("tool '" + name + "' requires human approval")
                : Decision.allow();
    }

    /**
     * Ask for an approval before the calls {@code predicate} selects, a
     * transfer above an amount for instance; allow the others.
     */
    @Experimental
    static ToolPolicy requireApprovalWhen(BiPredicate<String, Map<String, Object>> predicate, String reason) {
        Objects.requireNonNull(predicate, "predicate");
        Objects.requireNonNull(reason, "reason");
        return (name, args) -> predicate.test(name, args)
                ? Decision.requireApproval(reason)
                : Decision.allow();
    }

    /**
     * Allow only the listed tool names; deny everything else.
     */
    static ToolPolicy allowList(String... allowed) {
        Set<String> set = new HashSet<>(Arrays.asList(Objects.requireNonNull(allowed, "allowed")));
        return (name, args) -> set.contains(name)
                ? Decision.allow()
                : Decision.deny("tool '" + name + "' is not in the allow-list");
    }

    /**
     * Deny the listed tool names; allow everything else.
     */
    static ToolPolicy denyList(String... denied) {
        Set<String> set = new HashSet<>(Arrays.asList(Objects.requireNonNull(denied, "denied")));
        return (name, args) -> set.contains(name)
                ? Decision.deny("tool '" + name + "' is denied")
                : Decision.allow();
    }

    /**
     * Build a custom rule using a {@link BiPredicate} on
     * {@code (toolName, arguments)}.
     */
    static ToolPolicy when(BiPredicate<String, Map<String, Object>> predicate, String denialReason) {
        Objects.requireNonNull(predicate, "predicate");
        Objects.requireNonNull(denialReason, "denialReason");
        return (name, args) -> predicate.test(name, args)
                ? Decision.allow()
                : Decision.deny(denialReason);
    }

    /**
     * Compose two policies — both must allow for the call to pass. Useful for
     * stacking, e.g. {@code allowList(...).and(custom(...))}. A denial from
     * either one wins over a request for approval from the other.
     */
    default ToolPolicy and(ToolPolicy other) {
        Objects.requireNonNull(other, "other");
        return (name, args) -> {
            Decision first = this.check(name, args);
            if (first.allowed()) {
                return other.check(name, args);
            }
            if (first.requiresApproval()) {
                Decision second = other.check(name, args);
                return second.allowed() || second.requiresApproval() ? first : second;
            }
            return first;
        };
    }

    /**
     * Outcome of a {@link #check} call: allowed, denied, or waiting for an
     * approval. A call that waits is not allowed, so {@link #denied()} is true
     * for it as well: code that only tells allow from deny keeps the tool
     * from running.
     */
    record Decision(boolean allowed, @Nullable String reason, boolean requiresApproval) {

        public Decision(boolean allowed, @Nullable String reason) {
            this(allowed, reason, false);
        }

        public static Decision allow() {
            return new Decision(true, null);
        }

        public static Decision deny(String reason) {
            return new Decision(false, Objects.requireNonNull(reason, "reason"));
        }

        /** The call may run once a human approved the tool for this run. */
        @Experimental
        public static Decision requireApproval(String reason) {
            return new Decision(false, Objects.requireNonNull(reason, "reason"), true);
        }

        public boolean denied() {
            return !allowed;
        }
    }
}
