---
description: "Use AF4J from Kotlin: the same artifacts as a Java application, the README workflow in Kotlin, the policy factories named when, JSpecify nullability and streaming events."
---

# Using AF4J from Kotlin

From Kotlin you call the same Java API and add the same artifacts as a Java application. Use Java 17 or later and the Spring Boot / Spring AI versions listed in [Getting started](getting-started.md).

## Dependencies

Add the same starter as a Java application. The workflow below also uses JDBC checkpoints, which need the separate checkpoint module:

```xml
<dependency>
    <groupId>io.github.datallmhub</groupId>
    <artifactId>agentflow4j-starter</artifactId>
    <version>1.1.0</version>
</dependency>
<dependency>
    <groupId>io.github.datallmhub</groupId>
    <artifactId>agentflow4j-checkpoint</artifactId>
    <version>1.1.0</version>
</dependency>
```

With Gradle (Kotlin DSL):

```kotlin
dependencies {
    implementation("io.github.datallmhub:agentflow4j-starter:1.1.0")
    implementation("io.github.datallmhub:agentflow4j-checkpoint:1.1.0")
}
```

The examples below target JVM 17.

## The README workflow in Kotlin

Supply your configured `ChatClient`, tool callbacks whose declared names are `search`, `fetch` and `refund`, cost estimator/meter, and JDBC infrastructure. The estimator and meter use the same currency unit, so a run limit of `0.50` means $0.50 only when they report dollar costs.

```kotlin
import io.github.datallmhub.agentflow4j.checkpoint.CheckpointCodec
import io.github.datallmhub.agentflow4j.checkpoint.JdbcCheckpointStore
import io.github.datallmhub.agentflow4j.core.AgentContext
import io.github.datallmhub.agentflow4j.core.AgentResult
import io.github.datallmhub.agentflow4j.graph.AgentGraph
import io.github.datallmhub.agentflow4j.graph.ApprovalGate
import io.github.datallmhub.agentflow4j.graph.BudgetLimits
import io.github.datallmhub.agentflow4j.graph.BudgetPolicy
import io.github.datallmhub.agentflow4j.graph.CostEstimator
import io.github.datallmhub.agentflow4j.graph.CostMeter
import io.github.datallmhub.agentflow4j.graph.ResumeOptions
import io.github.datallmhub.agentflow4j.graph.RunOptions
import io.github.datallmhub.agentflow4j.graph.ToolPolicy
import io.github.datallmhub.agentflow4j.squad.ExecutorAgent
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.tool.ToolCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

fun refundGraph(
    chatClient: ChatClient,
    search: ToolCallback,
    fetch: ToolCallback,
    refund: ToolCallback,
    estimator: CostEstimator,
    meter: CostMeter,
    jdbcTemplate: JdbcTemplate,
    txManager: PlatformTransactionManager,
    codec: CheckpointCodec,
): AgentGraph {
    val analyst = ExecutorAgent.builder()
        .chatClient(chatClient)
        .systemPrompt("Analyse this request.")
        .tools(search, fetch, refund)
        .toolPolicy(ToolPolicy.allowList("search", "fetch"))
        .build()
    val refunder = ExecutorAgent.builder()
        .chatClient(chatClient)
        .systemPrompt("Refund the order.")
        .tools(refund)
        .build()

    return AgentGraph.builder()
        .addNode("analyse", analyst)
        .addNode("refund", refunder)
        .addEdge("analyse", "refund")
        .budgetPolicy(BudgetPolicy.hierarchical(BudgetLimits.run(0.50), estimator, meter))
        .approvalGate(ApprovalGate.requireFor("refund"))
        .checkpointStore(JdbcCheckpointStore(jdbcTemplate, txManager, codec))
        .build()
}

fun processRefund(graph: AgentGraph): AgentResult = graph.invoke(
    AgentContext.of("Process this refund request"),
    RunOptions.ofRunId("refund-4521"),
)

fun approveRefund(graph: AgentGraph): AgentResult =
    graph.resume("refund-4521", ResumeOptions.ofApproval("refund"))
```

The analyst may call only the registered `search` and `fetch` tools. The graph pauses before the refund node until approval, and JDBC checkpoints let you resume the same run after a restart. See [Approval gate](approval-gate.md) for the pause/resume lifecycle.

## Java methods named `when`

`when` is a Kotlin keyword. Escape the Java factory name with backticks for all three policy APIs:

```kotlin
import io.github.datallmhub.agentflow4j.graph.ApprovalGate
import io.github.datallmhub.agentflow4j.graph.StatePolicy
import io.github.datallmhub.agentflow4j.graph.ToolPolicy

val toolPolicy: ToolPolicy = ToolPolicy.`when`({ name, args ->
    val amount = args["amount"]
    !(name == "payment.transfer" && amount is Number && amount.toDouble() > 1000.0)
}, "payment amount exceeds 1000")

val statePolicy: StatePolicy = StatePolicy.`when`({ key, value ->
    !(key.name() == "payment.amount" && value is Number && value.toDouble() > 1000.0)
}, "payment.amount exceeds 1000")

val approvalGate: ApprovalGate = ApprovalGate.`when`({ node, _ ->
    node == "refund"
}, "refund needs approval")
```

A false predicate denies the tool call or state write. For `ApprovalGate`, a true predicate pauses before the matching node. Attach these policies to the relevant agent or graph builder; declaring them alone does not enforce them.

## Nullability

The `core`, `graph`, `squad` and `checkpoint` packages are annotated with JSpecify's `@NullMarked`. Kotlin sees their Java reference types as non-null by default when using a compiler with JSpecify support; explicitly nullable API types remain nullable. These examples are checked with Kotlin 2.2.21, which enables [strict JSpecify interpretation by default](https://kotlinlang.org/docs/whatsnew21.html#change-of-jspecify-nullability-mismatch-diagnostics-severity-to-strict). See [Typed state](state.md) for the state API.

## Streaming events

`invokeStream` returns Reactor's `Flux<AgentEvent>`. The Java sealed interface works with Kotlin's exhaustive `when`; use the Java record accessors to read event data:

```kotlin
import io.github.datallmhub.agentflow4j.core.AgentContext
import io.github.datallmhub.agentflow4j.core.AgentEvent
import io.github.datallmhub.agentflow4j.graph.AgentGraph
import io.github.datallmhub.agentflow4j.graph.RunOptions
import reactor.core.Disposable

fun observe(graph: AgentGraph, context: AgentContext): Disposable =
    graph.invokeStream(context, RunOptions.ofRunId("stream-1")).subscribe { event ->
        when (event) {
            is AgentEvent.Token -> print(event.chunk())
            is AgentEvent.ToolCallStart -> println("Calling ${event.toolName()}")
            is AgentEvent.ToolCallEnd -> println("${event.record().name()} finished")
            is AgentEvent.NodeTransition -> println("${event.from()} -> ${event.to()}")
            is AgentEvent.Scoped -> println("[${event.node()}] ${event.event()}")
            is AgentEvent.Completed -> println("Run completed: ${event.result().text() ?: "no text"}")
        }
    }
```

The caller owns the returned subscription and can dispose it with `dispose()`. Calling `observe` subscribes to the stream; [Streaming](streaming.md) explains event delivery and error handling.
