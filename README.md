# AgentFlow4J (AF4J)

[![GitHub stars](https://img.shields.io/github/stars/datallmhub/agentflow4j?style=social)](https://github.com/datallmhub/agentflow4j/stargazers)
[![build](https://github.com/datallmhub/agentflow4j/actions/workflows/build.yml/badge.svg)](https://github.com/datallmhub/agentflow4j/actions)
[![Java 17+](https://img.shields.io/badge/Java-17%2B-blue)](https://adoptium.net/)
[![Spring AI](https://img.shields.io/badge/Spring%20AI-2.1-green)](https://docs.spring.io/spring-ai/reference/)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/datallmhub/agentflow4j)](https://github.com/datallmhub/agentflow4j/releases/latest)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.datallmhub/agentflow4j-starter)](https://central.sonatype.com/artifact/io.github.datallmhub/agentflow4j-starter)

AgentFlow4J is a Java framework for building AI agents and running them as multi-agent workflows on top of Spring AI. You build the agents, connect them in a graph, and the runtime handles the parts that usually get bolted on late: saving state so a run can pick up again after a crash, pausing until a person approves a step, limiting which tools an agent may call, and stopping a run before it spends more than you allowed.

It runs inside your Spring Boot application. There is no separate server to deploy or operate.

<p align="center">
<img width="1536" height="768" alt="AF4J: Build · Govern · Run" src="docs/images/hero.jpg" />
</p>

<p align="center">
<b>⭐ If AF4J looks useful, <a href="https://github.com/datallmhub/agentflow4j#top">star the repo</a>: it helps other Java teams find it.</b>
</p>

## A quick example

```java
// Build two agents. The analyst has three tools and may call only two of them
ExecutorAgent analyst = ExecutorAgent.builder()
    .chatClient(chatClient)
    .systemPrompt("Analyse this request.")
    .tools(search, fetch, refund)
    .toolPolicy(ToolPolicy.allowList("search", "fetch"))
    .build();

ExecutorAgent refunder = ExecutorAgent.builder()
    .chatClient(chatClient)
    .systemPrompt("Refund the order.")
    .tools(refund)
    .build();

// Connect them in a graph, with a spending cap, a human approval before the refund
// and checkpoints in a database
AgentGraph graph = AgentGraph.builder()
    .addNode("analyse", analyst)
    .addNode("refund", refunder)
    .addEdge("analyse", "refund")
    .budgetPolicy(BudgetPolicy.hierarchical(BudgetLimits.run(0.50), estimator, meter))
    .approvalGate(ApprovalGate.requireFor("refund"))
    .checkpointStore(new JdbcCheckpointStore(jdbcTemplate, txManager, codec))
    .build();

AgentResult result = graph.invoke(AgentContext.of("Process this refund request"),
                                 RunOptions.ofRunId("refund-4521"));
```

The analyst has three tools registered, but its `ToolPolicy` only lets it call `search` and `fetch`. The `BudgetPolicy` stops the run before any call that would take it past $0.50, going by your own cost estimate. The `ApprovalGate` pauses the run before `refund` until someone approves it, and since the state is checkpointed, that can happen an hour later or after a restart:

```java
graph.resume("refund-4521", ResumeOptions.ofApproval("refund"));
```

AF4J does not decide who is allowed to approve. That check stays in your application, as explained in [Approval gate](docs/approval-gate.md#who-approves).

## Try the demo

```bash
git clone https://github.com/datallmhub/agentflow4j.git
cd agentflow4j
mvn install -DskipTests -q
mvn -pl agentflow4j-samples exec:java
```

This runs `SupportTriageDemo`, a customer-support workflow that triages a ticket, hands it to a specialist agent, checks the draft against a policy and writes the reply. You don't need an API key: without one the demo uses deterministic stubs, and if `MISTRAL_API_KEY` is set it calls Mistral instead.

To see `ToolPolicy`, `ApprovalGate` and budgets at work, follow the [governed execution tutorial](docs/tutorials/stop-your-agent-burning-money.md). The other demos are listed in [Samples](docs/samples.md), and there is a [live demo](https://huggingface.co/spaces/datallmhub/multi-agent-customer-ops) of a governed customer-support workflow on Hugging Face.

## What it covers

| Area | What you get | Main types |
|---|---|---|
| Orchestration | Graphs of agents with routing, loops and fan-out | `AgentGraph`, `CoordinatorAgent`, `ParallelAgent` |
| Governance | Rules for which tools an agent may call, which state it may write and how much a run may spend | `ToolPolicy`, `StatePolicy`, `BudgetPolicy` |
| Durable runs | Checkpoints in JDBC or Redis, so a run resumes from its last checkpoint after a restart | `JdbcCheckpointStore`, `RedisCheckpointStore` |
| Human approval | A run pauses before a sensitive node and resumes once someone approves | `ApprovalGate` |
| Failure handling | Retries that depend on why a call failed, and routing to a fallback | `RetryPolicy`, `FailureClassifier`, `BudgetAwareRouter` |
| Parallel branches | Independent branches run at the same time, and the result never depends on which one finished first | fan-out on direct edges, `maxConcurrency`, `StateConflictException` |
| MCP tools | Tools exposed by an MCP server go through the same `ToolPolicy` | `ExecutorAgent.toolProviders(...)` |
| Coding agent | A node can hand a coding task to OpenHands and stay under the same rules | `OpenHandsAgent` |
| Observability | Micrometer metrics, a run log, lifecycle hooks and streaming events | Micrometer, `RunLog`, `AgentListener`, `Flux<AgentEvent>` |

There are two ways to write a workflow. The Squad API is the short one: a coordinator routes between agents and you configure very little. The Graph API is the explicit one, for flows you want to spell out, loops included. [Two API levels](docs/two-api-levels.md) shows both.

Since 1.0, the public API of `agentflow4j-core`, `agentflow4j-graph`, `agentflow4j-checkpoint`, `agentflow4j-squad` and `agentflow4j-test` is stable, and breaking changes wait for 2.0. Types marked `@Experimental` are not covered. That includes the `agentflow4j-openhands` module, because it follows the OpenHands V1 API.

## Installation

You need Java 17 or later, Spring Boot 4.2 and Spring AI 2.1. On Spring Boot 3.5 with Spring AI 1.0 or 1.1, use AF4J 1.0.2 instead.

```xml
<dependency>
    <groupId>io.github.datallmhub</groupId>
    <artifactId>agentflow4j-starter</artifactId>
    <version>1.1.0</version>
</dependency>
```

The artifacts are on Maven Central. [Getting started](docs/getting-started.md) covers Gradle and lists the modules.

The documentation follows `main`, which is ahead of the last release. What is not in 1.1.0 yet says "from 1.2.0" where it is described: holding a tool call until someone approves it, `ApprovalVerifier`, `exclusiveResume`, `ToolCallRedactor` and `rejectUngovernedTools`.

## Documentation

- [Two API levels](docs/two-api-levels.md): Squad or Graph, when to use which, with code
- [LLM providers](docs/llm-providers.md): switching between Mistral, OpenAI, Claude, Gemini and Ollama in two lines of config
- [Typed state](docs/state.md): `StateKey<T>` instead of `Map<String, Object>`
- [Using AF4J from Kotlin](docs/kotlin.md): Java interop, policy factories and streaming events
- [Tool policy](docs/tool-policy.md): allow or deny a tool call, per agent, with rules that can read its arguments, and from 1.2.0 hold a call until someone approves it
- [State policy](docs/state-policy.md): allow or deny writes to a `StateKey<T>`, with rules that can read the value being written
- [Parallel branches](docs/parallel.md): fan-out, join, state merge, and an approval that pauses a single branch
- [MCP tools](docs/mcp.md): MCP tools under a `ToolPolicy`, with the audit trail
- [OpenHands](docs/openhands.md): handing off a coding task without blocking a thread or starting it twice
- [Approval gate](docs/approval-gate.md): pausing and resuming on sensitive nodes
  - [Recipe: approval via Slack](docs/recipes/approval-via-slack.md): asynchronous, about 30 lines
- [Resilience and error handling](docs/resilience.md): retries, circuit breaker, budget policy
  - [Recipe: durable runs](docs/recipes/durable-runs.md): a crash in the middle of a workflow, then a resume
- [Observability](docs/observability.md): Micrometer metrics, tags, listeners
- [Run log](docs/run-log.md): a structured timeline of each run that you can replay
- [Streaming](docs/streaming.md): tokens, transitions and tool calls as a `Flux<AgentEvent>`
- [Testing without an LLM](docs/testing.md): `MockAgent` and `TestGraph`
- [Validation](docs/validation.md): each guarantee, the test behind it, and what that test doesn't prove
- [Samples](docs/samples.md): the runnable examples in this repository
- Migration guides: [0.7 to 0.8](docs/migration-0.8.md), [0.8 to 0.9](docs/migration-0.9.md), and the [1.1.0 release notes](https://github.com/datallmhub/agentflow4j/releases/tag/v1.1.0) for the move to Spring Boot 4.2 and Spring AI 2.1

The [AF4J Cookbook](https://github.com/datallmhub/agentflow4j-cookbook) has eleven standalone recipes you can copy: a RAG agent, ticket triage, web research, a Slack bot, batch processing, cost-aware routing, a governed MCP agent, a self-correcting writer, LLM as a judge, a parallel research squad and a governed OpenHands workflow. Each one is its own Maven module and runs locally against Ollama.

For a walkthrough of governed execution from start to finish, read [Stop your AI agent from burning $1000 overnight](docs/tutorials/stop-your-agent-burning-money.md).

## Roadmap

- **1.x, next:** wider lifecycle hook coverage, a streaming scheduler for parallel branches, more cookbook recipes.
- **2.0, still exploring:** Temporal-like interruption, compensation and sagas, OpenTelemetry tracing.

The [release notes](https://github.com/datallmhub/agentflow4j/releases) list what shipped in each version since 0.7.

## Contributing and license

Issues, ideas and pull requests are welcome, see [CONTRIBUTING.md](CONTRIBUTING.md).

Released under the [Apache 2.0 License](LICENSE). AF4J is not an official Spring project.
