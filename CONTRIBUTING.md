# Contributing

Bug reports, focused PRs, recipe improvements, and new adapters are welcome.
This guide explains how to build the project, find the right module, and open a PR.

## Prerequisites

- Java 17+
- Maven 3.9+
- Docker is optional if you run Postgres or Redis locally. The bundled
  checkpoint tests use H2 and a Mockito double.

## Build and test

```bash
git clone https://github.com/datallmhub/agentflow4j.git
cd agentflow4j
mvn -B clean install -P coverage-check
```

After `install` puts the reactor artifacts in your local Maven repository,
run the Support Triage demo. It uses mock agents and needs no API key.

```bash
mvn -pl agentflow4j-samples exec:java
```

Run the graph tests and the tests of its reactor dependencies.

```bash
mvn -pl agentflow4j-graph -am test
```

CI runs `mvn -B verify -P coverage-check` on Java 17 and 21. The
[`spring-ai-compat` job](.github/workflows/build.yml) also tests Spring AI 1.0
and 1.1 on Spring Boot 3.5 with Java 17. To reproduce both matrix jobs, run each
command from the repository root. The sample module uses provider APIs that differ
between Spring AI versions, so these jobs exclude it.

```bash
mvn -B clean verify -pl '!agentflow4j-samples' -Dspring-boot.version=3.5.16 -Dspring-ai.version=1.0.9 -Dtomcat.version=10.1.62 -Dmcp.version=1.1.5
mvn -B clean verify -pl '!agentflow4j-samples' -Dspring-boot.version=3.5.16 -Dspring-ai.version=1.1.8 -Dtomcat.version=10.1.62 -Dmcp.version=1.1.5
```

## Docs

From the repository root, install MkDocs Material and check that the site builds.

```bash
python -m pip install mkdocs-material
SOCIAL_CARDS=false mkdocs build --strict
```

Run `SOCIAL_CARDS=false mkdocs serve` for a live preview. Disabling social cards
lets you build and preview the site without the Cairo dependency used on CI.

## Project layout

The repository is a Maven multi-module project. Each module has a single
responsibility:

| Module | Scope |
|---|---|
| `core` | API primitives only (`Agent`, `AgentContext`, `StateKey`, …). No transitive dependency on Spring AI. |
| `graph` | `AgentGraph` runtime, `RetryPolicy`, `CircuitBreakerPolicy` SPI, `CheckpointStore` contract. |
| `squad` | Higher-level agents: `CoordinatorAgent`, `ExecutorAgent`, `ReActAgent`, `ParallelAgent`. |
| `checkpoint` | `JdbcCheckpointStore`, `RedisCheckpointStore`, Jackson codec. |
| `openhands` | OpenHands adapter that delegates coding tasks from a graph node. |
| `resilience4j` | Adapter implementing `CircuitBreakerPolicy` against Resilience4j. |
| `cli-agents` | Adapts Spring AI Community's CLI agent models as graph nodes. |
| `starter` | Spring Boot auto-config, properties, Micrometer listener. |
| `playground` | Web playground for chatting with Spring `Agent` beans. |
| `samples` | Runnable demos (no API key required by default). |
| `test` | Test fixtures (`MockAgent`, `TestGraph`) shared across module test suites. |
| `benchmarks` | JMH benchmarks for graph execution and checkpoint stores. |

Keep new adapters and integrations behind a fresh module rather than enlarging
an existing one. Don't push provider-specific code into `graph` or `core`.

## Commit conventions

Subject lines use the imperative mood, fit on ~70 characters, and describe the
change rather than the file. The body (optional) explains *why*, not *what*.

```
Expose ParallelAgent.maxConcurrency on the builder

The pool size was hard-coded to min(branches, 8), which blocks throttling
against rate-limited upstreams. maxConcurrency(int) is now configurable on
the builder, default 8 to preserve current behaviour.
```

Squash unrelated changes into separate commits. A PR can carry several
commits as long as each one is self-contained.

## Pull requests

- Fork, branch from `main`, push to your fork, open the PR against
  `datallmhub/agentflow4j:main`.
- Describe the motivation in the PR body, not just the diff. If the change
  affects API surface or default behaviour, call it out explicitly.
- Add or update tests for any behavioural change. The `agentflow4j-test`
  module exposes `MockAgent` / `TestGraph` to keep tests LLM-free.
- CI must be green before review.

## Reporting bugs

Open an issue with:

- the AgentFlow4j version,
- a minimal reproducer, for example a short `main()` using the smoke-test
  pattern in the consumer-test demo,
- the observed vs. expected behaviour.

## License

By contributing you agree that your code will be released under the
[Apache License 2.0](LICENSE).
