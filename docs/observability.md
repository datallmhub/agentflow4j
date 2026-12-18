# Observability

When `agentflow4j-starter` is on the classpath and a `MeterRegistry` bean is present, a `MicrometerAgentListener` is auto-registered. It emits four metrics per graph run.

## Metrics

| Metric | Tags | Description |
|--------|------|-------------|
| `agents.execution.count` | `agent`, `graph`, `status` (`success`/`error`/`interrupted`) | Per-node execution count |
| `agents.execution.duration` | `agent`, `graph`, `outcome` (`success`/`error`/`interrupted`) | Per-node execution time |
| `agents.graph.transitions` | `graph`, `from`, `to` | Node-to-node transitions |
| `agents.execution.errors` | `agent`, `graph`, `cause` | Error count by type |

## Per-node latency percentiles

The `outcome` tag on `agents.execution.duration` separates real executions
(`success`, `error`) from nodes paused by an approval gate or budget
(`interrupted`, recorded with a duration of 0), so interrupted nodes don't
pull latency percentiles down. Filter on `outcome="success"` for the latency
of completed calls.

Percentiles need a histogram, which Micrometer doesn't publish by default.
Turn it on per meter in your Spring Boot application (the library leaves this
off because it multiplies the number of time series):

```properties
management.metrics.distribution.percentiles-histogram.agents.execution.duration=true
```

With the histogram published to Prometheus, p95 latency per node is:

```promql
histogram_quantile(0.95,
  sum by (agent, le) (
    rate(agents_execution_duration_seconds_bucket{outcome="success"}[5m])))
```

## Toggling

```yaml
agentflow4j:
  observability:
    metrics: true      # default; disable to skip the Micrometer listener
```

The deprecated `agentflow4j.observability.events` setting is still accepted for
compatibility, but it does not control the events emitted by `invokeStream()`.

## Custom listeners

`AgentListener` is the underlying SPI. Implement it and register the bean to plug your own observability: logs, traces, audit log, anything.

```java
@Bean
AgentListener auditListener() {
    return new AgentListener() {
        @Override
        public void onNodeExit(String graph, String node, AgentResult r, long ns) {
            audit.record(graph, node, r, Duration.ofNanos(ns));
        }
    };
}
```

Multiple listeners can be registered side-by-side; they are all invoked.

## Lifecycle hooks

Every hook has an empty default, so a listener overrides only what it needs. The same hooks fire from `invoke` and `invokeStream`.

| Hook | Fires when |
|------|------------|
| `onNodeEnter` / `onNodeExit` | A node starts / returns |
| `onNodeError` | A node fails (after retries) |
| `onTransition` | The graph moves from one node to the next |
| `onGraphComplete` | The run ends |
| `onCheckpoint` | A checkpoint has been persisted |
| `onToolCall` | Once per tool call a node reported, before `onNodeExit` |
| `onApprovalRequired` | An `ApprovalGate` pauses the run; carries the `ApprovalRequest` |
| `onBudgetExceeded` | A node is interrupted for budget; the interrupt payload is a `BudgetPolicy.Breach` when the policy refused the call |

A listener that throws is logged and skipped: it never fails the run.

```java
@Bean
AgentListener approvalNotifier(SlackClient slack) {
    return new AgentListener() {
        @Override
        public void onApprovalRequired(String graph, ApprovalRequest request) {
            slack.post("#approvals", request.nodeName() + ": " + request.reason());
        }
    };
}
```
