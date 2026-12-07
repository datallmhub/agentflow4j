---
description: "AgentFlow4J (AF4J) is a Java framework for building AI agents and running them as multi-agent workflows on top of Spring AI, with checkpoints, human approval, tool policies and budget limits built in."
---

# AgentFlow4J (AF4J)

**Build AI agents you can trust in production.**

AgentFlow4J is a Java framework for building AI agents and running them as multi-agent workflows on top of Spring AI. It runs inside your Spring Boot application: there is no separate server to deploy or operate.

**Build** agents and connect them in a graph · **Govern** their tools, state and spend · **Run** them with checkpoints and human approval

[:material-rocket-launch: Get started](getting-started.md){ .md-button .md-button--primary }
[:material-book-open: Core concepts](concepts.md){ .md-button }
[:material-github: GitHub](https://github.com/datallmhub/agentflow4j){ .md-button }

---

## Why AF4J?

- Build multi-agent workflows with explicit orchestration
- Persist execution across failures and restarts
- Add human approval where it matters
- Control tool access and AI spend
- Run natively on the JVM and Spring ecosystem

---

## Core capabilities

| Capability | What it does | AF4J |
|---|---|---|
| **Multi-agent orchestration** | Build agent teams with routing and fan-out | `AgentGraph`, `CoordinatorAgent`, `ParallelAgent` |
| **Governance** | Control what agents can call, change, or spend | `ToolPolicy`, `StatePolicy`, `BudgetPolicy` |
| **Durable execution** | Survive restarts, resume from last checkpoint | `JdbcCheckpointStore`, `RedisCheckpointStore` |
| **Human-in-the-loop** | Pause before critical actions, resume on approval | `ApprovalGate` |
| **Resilience** | Classify failures, retry smart, route to fallback | `RetryPolicy`, `FailureClassifier`, `BudgetAwareRouter` |
| **Parallel branches** | Run independent branches at the same time, with a result that never depends on which one finished first | fan-out on direct edges, `maxConcurrency`, `StateConflictException` |
| **MCP tools** | Put the tools of an MCP server under the same `ToolPolicy` | `ExecutorAgent.toolProviders(...)` |
| **Coding agent** | Hand a coding task to OpenHands under the same rules | `OpenHandsAgent` |
| **Observability** | Metrics, run logs, lifecycle hooks, streaming events | Micrometer, `RunLog`, `AgentListener`, `Flux<AgentEvent>` |

---

## Install

AF4J is on [Maven Central](https://central.sonatype.com/artifact/io.github.datallmhub/agentflow4j-starter). It requires Java 17+, Spring Boot 4.2 and Spring AI 2.1:

```xml
<dependency>
    <groupId>io.github.datallmhub</groupId>
    <artifactId>agentflow4j-starter</artifactId>
    <version>1.1.0</version>
</dependency>
```

See [Getting started](getting-started.md) for Gradle and the first agent.

These pages follow `main`, which is ahead of the last release. What is not in 1.1.0 yet says "from 1.2.0" where it is described.

---

## Try the demo in 5 minutes

```bash
git clone https://github.com/datallmhub/agentflow4j.git
cd agentflow4j
mvn install -DskipTests -q
mvn -pl agentflow4j-samples exec:java
```

Runs `SupportTriageDemo`: a customer-support workflow that triages a ticket, routes it to a specialist agent, checks the draft against a policy and writes the reply. No API key required. For `ToolPolicy`, `ApprovalGate` and budgets at work, follow the [governed execution tutorial](tutorials/stop-your-agent-burning-money.md).

---

## Where to next

- **New here?** Start with [Core concepts](concepts.md).
- **Ready to code?** Follow the [Getting started](getting-started.md) guide.
- **Want runnable examples?** The [Cookbook](https://github.com/datallmhub/agentflow4j-cookbook) has eleven self-contained Java recipes.
- **Building for production?** [Durable runs](recipes/durable-runs.md) shows how to survive a mid-workflow crash.
- **Want proof?** [Validation](validation.md) lists every guarantee with the test behind it, and what that test does not prove.
- **Worried about cost?** [Stop your agent burning $1000 overnight](tutorials/stop-your-agent-burning-money.md) walks through every governance gate.

---

!!! note "Scope"
    AF4J is an independent open-source project. It is **not** an official Spring project.
