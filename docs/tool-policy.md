---
description: "Restrict which tools an AI agent may call in Java/Spring with AF4J. Allow-lists, deny-lists and argument-aware rules: block shell.execute before the call leaves the agent's process."
---

# Tool Policy

A `ToolPolicy` is an allow/deny gate evaluated **before** an agent invokes a tool. It is the first concrete piece of the *governed execution* model: a small, dedicated SPI that you can ship without buying into a larger advisor framework.

## When to use it

- **Hard limits**: forbid an agent from ever calling `shell.execute` or `filesystem.write`.
- **Argument-aware rules**: refuse `payment.transfer` when the `amount` exceeds a threshold.
- **Per-agent capability scope**: the *researcher* may call `web.search`, the *writer* may not.

`ToolPolicy` is intentionally narrow. It does **not** modify arguments, sandbox the execution, or rewrite the result.

## The SPI

```java
@FunctionalInterface
public interface ToolPolicy {
    Decision check(String toolName, Map<String, Object> arguments);
    // factories: allowList(...), denyList(...), when(...), ALLOW_ALL, DENY_ALL
    // composition: policy.and(other)
}
```

`Decision` carries `allowed` plus a denial reason. When denied, the wrapping `ToolCallback` throws Spring AI's `ToolExecutionException` with the `ToolPolicyViolation` as its cause. Spring AI returns the denial reason to the model as the tool result, so the model can react (explain, ask for help, try something else), and the denied attempt is recorded as a failed `ToolCallRecord`. The real tool is never invoked.

## Attaching a policy to an executor

```java
ToolPolicy policy = ToolPolicy.allowList("web.search", "retrieval.search")
        .and(ToolPolicy.denyList("shell.execute"));

ExecutorAgent researcher = ExecutorAgent.builder()
        .name("researcher")
        .chatClient(chatClient)
        .tools(webSearchTool, retrievalTool, shellTool)
        .toolPolicy(policy)
        .build();
```

If the model tries to call `shell.execute`, the call is short-circuited before it reaches the underlying `ToolCallback`. The audit record (via `RecordingToolCallback`) captures the denied attempt with the reason.

## Composing rules

```java
ToolPolicy allowed     = ToolPolicy.allowList("web.search", "payment.transfer");
ToolPolicy noBigTransfers = ToolPolicy.when(
        (name, args) -> !("payment.transfer".equals(name)
                && args.get("amount") instanceof Number n
                && n.doubleValue() > 1000.0),
        "amount above 1000 requires approval");

ExecutorAgent agent = ExecutorAgent.builder()
        // ...
        .toolPolicy(allowed.and(noBigTransfers))
        .build();
```

`.and(other)` returns a new policy that requires both checks to pass. The first denial short-circuits, which is useful when one of the rules is expensive.

## Asking a human before a tool runs

*Available from 1.2.0.*

A policy can answer a third way: neither allow nor deny, but wait for an approval. It is optional: a policy that never returns `requireApproval` behaves as before.

```java
ExecutorAgent support = ExecutorAgent.builder()
        .chatClient(chatClient)
        .tools(lookupOrder, refundOrder)
        .toolPolicy(ToolPolicy.requireApprovalFor("refund_order"))
        .build();

AgentResult paused = graph.invoke(context, RunOptions.ofRunId("run-42"));
// paused.interrupt().reason()  -> "tool.approval.required:refund_order"
// paused.interrupt().payload() -> ToolApprovalRequest: the tool, its arguments, the reason

graph.resume("run-42", ResumeOptions.ofToolApproval("refund_order").approvedBy("alice"));
```

- The tool does not run. The call is not handed back to the model as a failure: the turn ends and the run pauses, with a checkpoint, like a node held by an [approval gate](approval-gate.md).
- `requireApprovalWhen((tool, args) -> ..., reason)` holds back only the calls you select, a refund above an amount for instance.
- Listeners get `onApprovalRequired` and `onApprovalGranted`, the run log gets both events, and an `ApprovalVerifier` is asked before a tool is approved, as for a node.
- Composed with `and`, a denial wins over a request for approval.

Three things to know. The approval is for the tool, for the rest of the run: later calls of that tool do not pause it again. On resume the node runs again from the start, so a tool that already ran earlier in the same turn runs a second time: keep such tools idempotent, or hold them back too. And the arguments shown to the approver go through the `ToolCallRedactor` of the agent.

`requireApproval` and `ofToolApproval` are `@Experimental`: their API may change in a minor release.

## Tools the policy does not see

The policy wraps the tools registered on the `ExecutorAgent`. Tools declared on the `ChatClient` itself, with `defaultToolCallbacks` for example, were never wrapped: they skip the policy and the tool-call record. From 1.2.0, the agent logs their names once when a policy is set. To refuse them instead:

```java
ExecutorAgent.builder()
        .chatClient(chatClient)
        .tools(lookupOrder)
        .toolPolicy(ToolPolicy.allowList("lookup_order"))
        .rejectUngovernedTools(true)
        .build();
```

## Keeping secrets out of the record

*Available from 1.2.0.*

Every call is recorded with its arguments and its result. A `ToolCallRedactor` rewrites that record before it leaves the agent, in the result, to listeners and in stream events:

```java
ExecutorAgent.builder()
        .toolCallRedactor(ToolCallRedactor.maskingArguments("password", "token", "iban")
                .and(ToolCallRedactor.truncatingResult(500)))
```

The tool still receives its real arguments and the model its real result. Both options are `@Experimental`: their API may change in a minor release.

## Default behaviour

The default policy on an `ExecutorAgent.Builder` is `ToolPolicy.ALLOW_ALL`. No wrapping happens, so there is **zero overhead** when a policy is not configured.

## Relationship to other governance pieces

`ToolPolicy` is one of four governance policies that compose on the same graph:

| Concern | Policy / gate |
|---|---|
| What tools may run | `ToolPolicy` |
| What state may change | [`StatePolicy`](state-policy.md) |
| What nodes need a human | [`ApprovalGate`](approval-gate.md) |
| What a run may spend | [`BudgetPolicy`](resilience.md#6-budget-policy-cost-gate) |

Each policy ships independently, so adopters can pick exactly the level of governance they need.
