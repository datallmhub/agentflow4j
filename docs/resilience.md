---
description: "Production error handling for Java multi-agent workflows in AF4J: retry with backoff, circuit breakers per node, budget policy capping cost per run/node/call, and human-in-the-loop checkpoints."
---

# Resilience & Error Handling

LLM-based workflows are inherently non-deterministic. Network failures, rate limits, and "hallucinations" are part of the game. `agentflow4j` provides built-in tools to handle these gracefully.

---

## 1. Automatic Retries

Retries are configured on the **graph**, either as a default for every node or
per-node when one step needs a different policy. `RetryPolicy.exponential` gives
you capped exponential backoff with jitter.

```java
import java.time.Duration;

AgentGraph graph = AgentGraph.builder()
    // default for every node: 3 attempts, 1s base delay, x2 backoff
    .retryPolicy(RetryPolicy.exponential(3, Duration.ofSeconds(1)))
    .addNode("research", researchAgent)
    // per-node override: this flaky step gets 5 attempts
    .addNode("write", writerAgent, RetryPolicy.exponential(5, Duration.ofMillis(500)))
    .addEdge("research", "write")
    .build();
```

The built-in factories are `RetryPolicy.none()` (no retry), `RetryPolicy.once()`
(one extra attempt, no delay), and `RetryPolicy.exponential(maxAttempts, baseDelay)`.
The check runs **before every attempt, including retries**.

### Reason-aware retries

Blindly retrying every failure wastes time and money: a `400 Bad Request` will
fail identically on the next attempt, while a `429 Too Many Requests` often tells
you *exactly* how long to wait via its `Retry-After` header. A `RetryPolicy`
carries a `FailureClassifier` that sorts each failure into one of three
categories:

| `FailureCategory` | What the graph does                                                       |
| ----------------- | ------------------------------------------------------------------------- |
| `TRANSIENT`       | Retry. If the failure carries a `Retry-After` hint, that delay is honoured **instead of** the computed backoff. |
| `PERMANENT`       | Stop immediately: no further attempts, the error is returned as-is.       |
| `OVER_BUDGET`     | Stop and surface an `InterruptRequest` (see [Budget Policy](#6-budget-policy-cost-gate)) so a human can approve more budget and resume. |

The **default** classifier (`FailureClassifier.defaults()`, installed on every
policy unless you replace it) already recognises the common cases:

- `IOException` / `TimeoutException` → `TRANSIENT`
- Spring AI / Spring Web `5xx` and `429` → `TRANSIENT` (a `429`'s `Retry-After` is parsed and honoured)
- other `4xx` → `PERMANENT`
- `BudgetExceededException` → `OVER_BUDGET`

Spring exceptions are detected by class name, so `agentflow4j-graph` keeps **zero
compile-time Spring dependency**.

#### Adding your own rules

Classifiers compose: your classifier handles the failures it knows about and
returns `null` for everything else, delegating to the default via `orElse`.

```java
FailureClassifier domainRules = cause -> {
    if (cause instanceof QuotaExhaustedException) {
        return FailureClassification.overBudget("monthly quota hit");
    }
    if (cause instanceof InvalidPromptException) {
        return FailureClassification.permanent("prompt rejected by guardrail");
    }
    return null; // unknown: let the default classifier decide
};

RetryPolicy policy = RetryPolicy.exponential(3, Duration.ofSeconds(1))
        .withClassifier(domainRules.orElse(FailureClassifier.defaults()));
```

`FailureClassification` exposes factories for each case:
`transientFailure()`, `transientFailure(Duration retryAfter)`, `permanent()`,
`permanent(String reason)`, and `overBudget(String reason)`. The optional
`reason` is recorded in logs and the audit trail.

A failure that no classifier recognises is `PERMANENT`. To retry unknown
failures too, end the chain with `FailureClassifier.alwaysTransient()`, as
`RetryPolicy.once()` does.

## 2. Structured Error Results

If an agent fails, it returns an `AgentResult` with error metadata. The framework doesn't just throw an exception; it allows you to inspect the failure.

```java
AgentResult result = agent.execute(context);
if (result.hasError()) {
    log.error("Agent failed: {}", result.error().message());
}
```

## 3. Circuit Breaker Support

`agentflow4j-resilience4j` adapts Resilience4j circuit breakers to graph nodes.
Add the adapter dependency (the examples below use the published 1.1.0 release):

```xml
<dependency>
    <groupId>io.github.datallmhub</groupId>
    <artifactId>agentflow4j-resilience4j</artifactId>
    <version>1.1.0</version>
</dependency>
```

### One breaker per node

Pass a `CircuitBreakerRegistry` to give each node name its own breaker. Nodes
with different names can then trip independently:

```java
import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.graph.AgentGraph;
import io.github.datallmhub.agentflow4j.graph.Node;
import io.github.datallmhub.agentflow4j.graph.RetryPolicy;
import io.github.datallmhub.agentflow4j.resilience4j.Resilience4jCircuitBreakerPolicy;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();
Resilience4jCircuitBreakerPolicy breakers =
        new Resilience4jCircuitBreakerPolicy(registry);
Agent lookup = context -> AgentResult.ofText("Replace with an upstream call");
Node lookupNode = Node.of("lookup", lookup, RetryPolicy.none(), breakers);
AgentGraph graph = AgentGraph.builder()
        .addNode(lookupNode)
        .build();
```

Replace the placeholder agent with your upstream call and configure the
registry's failure threshold, window and open-state wait for that service.
Reusing the registry also reuses a breaker for the same node name across graphs.

### One shared breaker

Pass a single `CircuitBreaker` instead when several nodes call the same upstream
and should share its failure count and open state:

```java
import io.github.resilience4j.circuitbreaker.CircuitBreaker;

CircuitBreaker shared = CircuitBreaker.ofDefaults("provider");
Resilience4jCircuitBreakerPolicy sharedPolicy =
        new Resilience4jCircuitBreakerPolicy(shared);
Node first = Node.of("first", lookup, RetryPolicy.none(), sharedPolicy);
Node second = Node.of("second", lookup, RetryPolicy.none(), sharedPolicy);
AgentGraph sharedGraph = AgentGraph.builder()
        .addNode(first)
        .addNode(second)
        .addEdge("first", "second")
        .build();
```

This block continues the imports and `lookup` agent from the previous example.

### Failures, open breakers and retries

For blocking graph execution (`invoke`), the breaker wraps **each individual
attempt** of `node.execute(context)`; the graph's retry loop wraps the breaker.
Every retried attempt therefore asks the breaker for permission again, and a
breaker can open before the retry policy has exhausted its attempts.

Only exceptions thrown from the agent can count as breaker failures, subject to
the Resilience4j configuration. Returning an `AgentResult` containing an
`AgentError` does **not** trip the breaker: to Resilience4j the supplier returned
normally. The graph can still classify and retry that error result according to
its retry policy.

An open breaker rejects the call with Resilience4j's
`CallNotPermittedException`, without executing the agent. The graph catches it
and returns a failed `AgentResult` whose `error().cause()` is that exception;
the default `ErrorPolicy.FAIL_FAST` stops the graph. A direct call to the
adapter's `execute` method throws the exception to its caller.

Retry classification still applies to a rejected call. The default classifier
treats `CallNotPermittedException` as permanent, so it does not retry it;
`RetryPolicy.once()` classifies all failures as transient and can retry even an
open-breaker rejection. Choose a classifier and delay appropriate to the
upstream rather than assuming every retry reaches the agent.

## 4. Loop Prevention

Graphs can accidentally create infinite loops. We provide a **max-iterations** guardrail to ensure that a workflow eventually terminates.

```java
AgentGraph graph = AgentGraph.builder()
    .maxIterations(10) // Fails if more than 10 iterations occur
    .build();
```

---

## 5. Human-in-the-loop

Sometimes, "resilience" means stopping and asking a human. By using **Checkpoints**, you can halt a workflow on a specific condition, notify a user via email/Slack, and resume once the human has provided the missing data.

---

## 6. Budget Policy (cost gate)

`RetryPolicy` counts attempts and elapsed time, but it is blind to **cost**. A single agent retrying a paid API overnight can quietly burn dollars. `BudgetPolicy` is a pluggable SPI that caps a run by cost, in whatever currency you choose (dollars, tokens, call counts).

### Three hierarchical tiers

A `BudgetLimits` has three caps, enforced in this order on every call:

| Scope  | Meaning                                                      |
| ------ | ------------------------------------------------------------ |
| `CALL` | Max cost of a **single** attempt: a $5 call against a $2 budget fails fast. |
| `NODE` | Max cumulative cost of one **node** over the entire run.     |
| `RUN`  | Max cumulative cost across **all nodes** in the run.         |

Any tier set to `Double.POSITIVE_INFINITY` is disabled. `BudgetLimits.run(double)` is shorthand for "only cap the run".

### Wiring a per-provider cost estimator

You supply two callbacks:

- **`CostEstimator`**: called **before** every attempt with `(nodeName, context)`. Return the worst-case cost of the upcoming call.
- **`CostMeter`**: called **after** a successful attempt with `(nodeName, result)`. Return the actual cost incurred, often derived from `AgentResult.usage()`.

Example: a dollar-denominated budget for an OpenAI-style provider charging $0.002 / 1K total tokens.

```java
double dollarsPerToken = 0.002 / 1000.0;

CostEstimator estimator = (node, ctx) -> {
    int promptTokens = ctx.messages().stream()
            .mapToInt(m -> m.getText().length() / 4)    // rough heuristic
            .sum();
    int worstCaseCompletion = 1024;
    return (promptTokens + worstCaseCompletion) * dollarsPerToken;
};

CostMeter meter = CostMeter.totalTokens().scaledBy(dollarsPerToken);

BudgetPolicy budget = BudgetPolicy.hierarchical(
        BudgetLimits.builder()
                .perRun(2.00)    // $2.00 hard cap per run
                .perNode(0.50)   // no single node may burn more than $0.50
                .perCall(0.10)   // refuse any single call > $0.10
                .build(),
        estimator,
        meter);

AgentGraph graph = AgentGraph.builder()
        .addNode("research", researchAgent)
        .addNode("write", writerAgent)
        .addEdge("research", "write")
        .budgetPolicy(budget)
        .build();
```

### How a breach surfaces

When `check` denies a call, the graph short-circuits the node and returns an `AgentResult` whose `interrupt()` is set:

```java
AgentResult result = graph.invoke(ctx);
if (result.isInterrupted() && result.interrupt().reason().startsWith("budget.exceeded:")) {
    BudgetPolicy.Breach breach = (BudgetPolicy.Breach) result.interrupt().payload();
    log.warn("Halted at scope={} (limit={}, projected={})",
            breach.scope(), breach.limit(), breach.projected());
    // Resume from a Checkpoint after a human approves more budget...
}
```

Because the breach uses the existing `InterruptRequest` mechanism it plugs into the human-in-the-loop / checkpoint flow described above: pause, notify, raise the limit, resume.

### Drop-in cost units

Need something simpler than dollars?

- **Call count**: `CostEstimator.perCall()` + `CostMeter.perCall()`. Limits become "max 20 calls per run".
- **Tokens**: `CostMeter.totalTokens()`, read directly from `AgentResult.usage()`; limits are expressed in tokens.

### Gotchas

- The default `BudgetPolicy` is `NOOP`. You only get cost protection after calling `.budgetPolicy(...)` on the builder.
- The policy gates **before every attempt, including retries**: a flaky node will not silently chew through your run budget.
- Counters live on the `BudgetPolicy` instance. Use a fresh instance per run (or per tenant) if you do not want spending to carry over.

### Spring Boot auto-configuration

With `agentflow4j-starter`, you can declare limits in `application.yml` instead of constructing `BudgetLimits` by hand. Set at least one of `per-run`, `per-node` and `per-call`, and define the beans they need:

- A `CostMeter` is always required, so that limits match the unit your meter reports.
- A `CostEstimator` is required with `per-call`, which is checked against the estimated cost before the call runs. Without `per-call` it is optional and defaults to `CostEstimator.zero()`: a call that goes over `per-node` or `per-run` completes, and the next attempt is refused.

The application fails to start if a required bean is missing or a limit is negative.

```yaml
agentflow4j:
  budget:
    per-run: 2.00
    per-node: 0.50
    per-call: 0.05
```

```java
static final double DOLLARS_PER_TOKEN = 0.002 / 1000.0;

@Bean
CostMeter costMeter() {
    return CostMeter.totalTokens().scaledBy(DOLLARS_PER_TOKEN);
}

@Bean
CostEstimator costEstimator() {
    return (node, ctx) -> {
        int promptTokens = ctx.messages().stream()
                .mapToInt(m -> m.getText().length() / 4)    // rough heuristic
                .sum();
        int worstCaseCompletion = 1024;
        return (promptTokens + worstCaseCompletion) * DOLLARS_PER_TOKEN;
    };
}
```

The auto-configured `BudgetPolicy` bean is **prototype-scoped**: each `getObject()` returns fresh spend counters. A graph keeps the policy it was built with, so build the graph for each run (or each tenant) with a new policy from `ObjectProvider<BudgetPolicy>`:

```java
AgentGraph graph = AgentGraph.builder()
        .addNode("research", researchAgent)
        .addNode("write", writerAgent)
        .addEdge("research", "write")
        .budgetPolicy(budgetPolicyProvider.getObject())
        .build();
```

### Cost-aware routing (budget-aware router)

A budget can do more than halt a run: it can *degrade gracefully*. The
**budget-aware router** (in `agentflow4j-squad`) routes to a **premium** agent
while there is budget left, then switches to a cheaper **fallback** agent once
the remaining budget at a chosen scope drops below a threshold. So instead of
stopping dead at the limit, the squad keeps answering on a budget model.

This is the one cost-aware routing lever that is both **deterministic** and
**provably cheaper**: classifying request complexity ex-ante with an LLM would
itself cost a call (chicken-and-egg), whereas reading the live `BudgetPolicy`
counters is free.

```java
import io.github.datallmhub.agentflow4j.squad.RoutingStrategy;
import io.github.datallmhub.agentflow4j.graph.BudgetPolicy;

BudgetPolicy budget = BudgetPolicy.hierarchical(
        BudgetLimits.builder().perRun(5.00).build(),
        estimator, meter);

// Use "premium" while >= $1.00 remains in the run budget, then "fallback".
RoutingStrategy router = RoutingStrategy.budgetAware(
        budget, BudgetPolicy.Scope.RUN, 1.00, "premium", "fallback");

CoordinatorAgent coordinator = CoordinatorAgent.builder()
        .executor("premium", premiumAgent)
        .executor("fallback", fallbackAgent)
        .routingStrategy(router)
        .build();
```

The router and the graph **must share the same `BudgetPolicy` instance** so the
router reads live spend. The decision is read from
`BudgetPolicy.remaining(scope, nodeName)`: while `remaining >= threshold` it
picks `premium`; once `remaining < threshold` (strictly less) it picks
`fallback`. Both executors must be registered or `selectExecutor` throws.

`remaining(...)` returns `Double.POSITIVE_INFINITY` for any unbounded scope (and
for the `NOOP` policy), so a budget-aware router wired to an uncapped scope
always stays on `premium`: fail-open, never silently cheap.
