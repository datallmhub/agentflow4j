package io.github.datallmhub.agentflow4j.graph;

import java.util.function.Consumer;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentError;
import io.github.datallmhub.agentflow4j.core.AgentEvent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.InterruptRequest;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs one node of a graph under its policies: the budget is reserved before
 * each attempt, a failure is classified, and a transient one is retried.
 */
final class NodeRunner {

    // Same category as before this code left AgentGraph, so existing log filters keep matching.
    private static final Logger log = LoggerFactory.getLogger(AgentGraph.class);

    private final String name;
    private final ErrorPolicy errorPolicy;
    private final RetryPolicy retryPolicy;
    private final BudgetPolicy budgetPolicy;

    NodeRunner(String name, ErrorPolicy errorPolicy, RetryPolicy retryPolicy, BudgetPolicy budgetPolicy) {
        this.name = name;
        this.errorPolicy = errorPolicy;
        this.retryPolicy = retryPolicy;
        this.budgetPolicy = budgetPolicy;
    }

    /** Streams the node: its events go to {@code events}, its result comes back. */
    NodeOutcome stream(Node node, AgentContext context, Consumer<AgentEvent> events) {
        return runWithPolicy(node, context, retryCount -> tryStream(node, context, events, retryCount));
    }

    private AgentResult tryStream(Node node, AgentContext context,
                                  Consumer<AgentEvent> events, int retryCount) {
        try {
            CircuitBreakerPolicy cb = node.circuitBreaker();
            AgentResult result = cb != null
                    ? cb.execute(node.name(), () -> consumeStream(node, context, events))
                    : consumeStream(node, context, events);
            AgentError err = result.error();
            if (err != null) {
                return AgentResult.failed(err.withRetryCount(retryCount));
            }
            return result;
        }
        catch (Throwable t) {
            reactor.core.Exceptions.throwIfJvmFatal(t);
            return AgentResult.failed(new AgentError(node.name(), t, retryCount));
        }
    }

    /**
     * Drains the node's event stream into {@code events} and returns the result
     * carried by the terminal {@link AgentEvent.Completed} event.
     */
    private static AgentResult consumeStream(Node node, AgentContext context,
                                             Consumer<AgentEvent> events) {
        AgentResult result = null;
        for (AgentEvent event : node.executeStream(context).toIterable()) {
            if (event instanceof AgentEvent.Completed completed) {
                result = completed.result();
            }
            else {
                events.accept(event);
            }
        }
        if (result == null) {
            throw new IllegalStateException("Node stream did not emit a Completed event");
        }
        return result;
    }

    NodeOutcome execute(Node node, AgentContext context) {
        return runWithPolicy(node, context, retryCount -> tryExecute(node, context, retryCount));
    }

    /** One attempt of a node, numbered from 0. */
    @FunctionalInterface
    private interface NodeAttemptFn {
        AgentResult run(int retryCount);
    }

    /**
     * Budget, retries and failure classification around the attempts of one
     * node. Blocking and streaming execution differ only in how an attempt is
     * made, so both go through this loop.
     */
    private NodeOutcome runWithPolicy(Node node, AgentContext context, NodeAttemptFn attempt) {
        long start = System.nanoTime();
        AgentResult result = null;
        RetryPolicy policy = effectivePolicy(node);
        int attempts = Math.max(1, policy.maxAttempts());
        for (int i = 0; i < attempts; i++) {
            if (Thread.currentThread().isInterrupted()) {
                // The run was cancelled or timed out while this node waited to
                // retry: starting it again would act after the caller gave up.
                result = AgentResult.failed(new AgentError(node.name(),
                        new InterruptedException("Node '" + node.name() + "' was cancelled"), i));
                break;
            }
            AgentResult gate = gateBudget(node.name(), context);
            if (gate != null) {
                return new NodeOutcome(gate, System.nanoTime() - start);
            }
            result = attempt.run(i);
            if (!result.hasError()) {
                budgetPolicy.record(node.name(), result);
                break;
            }
            budgetPolicy.release(node.name());
            AgentError err = result.error();
            if (err == null || err.cause() == null) {
                break;
            }
            FailureClassification classification = policy.classify(err.cause());
            if (classification.category() == FailureCategory.OVER_BUDGET) {
                String reason = classification.reason() != null
                        ? classification.reason()
                        : "node '" + node.name() + "' signaled budget exhaustion";
                log.warn("Node '{}' over-budget, interrupting: {}", node.name(), reason);
                result = AgentResult.interrupted(
                        new InterruptRequest("budget.exceeded:" + node.name(), reason));
                break;
            }
            boolean canRetry = i < attempts - 1
                    && classification.category() == FailureCategory.TRANSIENT;
            if (!canRetry) {
                if (classification.category() == FailureCategory.PERMANENT) {
                    log.warn("Node '{}' failed (PERMANENT), no retry: {}",
                            node.name(),
                            classification.reason() != null
                                    ? classification.reason()
                                    : err.cause().getClass().getSimpleName());
                }
                break;
            }
            long delay = classification.retryAfter() != null
                    ? classification.retryAfter().toMillis()
                    : policy.computeDelayMs(i + 1);
            log.warn("Node '{}' failed (TRANSIENT), retrying ({}/{}) after {}ms",
                    node.name(), i + 1, attempts - 1, delay);
            sleep(delay);
        }
        long duration = System.nanoTime() - start;

        AgentError err = result != null ? result.error() : null;
        if (err != null && errorPolicy == ErrorPolicy.SKIP_NODE) {
            log.warn("Node '{}' failed, skipping (policy=SKIP_NODE)", node.name(), err.cause());
        }

        return new NodeOutcome(result, duration);
    }

    /**
     * Asks the {@link BudgetPolicy} whether the upcoming attempt fits in the
     * configured budget, and has it set the estimate aside when it does. Returns {@code null} when the call is allowed,
     * otherwise an interrupted {@link AgentResult} carrying an
     * {@link InterruptRequest} that the caller can resume from.
     */
    @Nullable
    private AgentResult gateBudget(String nodeName, AgentContext context) {
        if (budgetPolicy == BudgetPolicy.NOOP) {
            return null;
        }
        BudgetPolicy.Decision decision = budgetPolicy.reserve(nodeName, context);
        if (decision.allowed()) {
            return null;
        }
        BudgetPolicy.Breach breach = decision.breach();
        log.warn("graph.budget.breach: graph={} node={} scope={} limit={} projected={}",
                name, nodeName, breach.scope(), breach.limit(), breach.projected());
        InterruptRequest request = new InterruptRequest(
                "budget.exceeded:" + breach.scope(), breach);
        return AgentResult.interrupted(request);
    }

    private RetryPolicy effectivePolicy(Node node) {
        RetryPolicy override = node.retryPolicy();
        return override != null ? override : retryPolicy;
    }

    private static void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private AgentResult tryExecute(Node node, AgentContext context, int retryCount) {
        try {
            CircuitBreakerPolicy cb = node.circuitBreaker();
            AgentResult result = cb != null
                    ? cb.execute(node.name(), () -> node.execute(context))
                    : node.execute(context);
            AgentError err = result.error();
            if (err != null) {
                return AgentResult.failed(err.withRetryCount(retryCount));
            }
            return result;
        }
        catch (Throwable t) {
            reactor.core.Exceptions.throwIfJvmFatal(t);
            return AgentResult.failed(new AgentError(node.name(), t, retryCount));
        }
    }
}
