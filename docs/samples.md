# Samples

The `agentflow4j-samples` module ships ready-to-run examples. All of them work without an API key unless explicitly noted.

## Running

Build and install the modules once, then run the samples module:

```bash
mvn install -DskipTests -q
mvn -pl agentflow4j-samples exec:java
```

This runs the default sample (`SupportTriageDemo`). To run another, override `exec.mainClass`:

```bash
mvn -pl agentflow4j-samples exec:java \
    -Dexec.mainClass="io.github.datallmhub.agentflow4j.samples.MinimalPipeline"
```

## Included samples

| Example | What it shows | Needs API key? |
|---|---|---|
| `SupportTriageDemo` (default) | B2B customer-ticket triage: graph + typed state + conditional routing + policy gate. Calls Mistral when `MISTRAL_API_KEY` is set, falls back to deterministic stubs otherwise. | optional |
| `MultiAgentCoordination` | Multi-agent routing with `CoordinatorAgent` | no |
| `MinimalPipeline` | Simple 2-step workflow using `AgentGraph` | no |
| `AdvancedGraphDemo` | Loops, conditions, state, listeners | no |
| `BudgetAwareRoutingDemo` | A `CoordinatorAgent` uses `BudgetPolicy` to switch from a simulated premium agent to a cheaper fallback when the remaining run budget drops below a threshold. Runs offline. | no |
| `HnRadarDemo` | Four-node graph (`parse` → `search` → `classify` → `synthesize`) that produces a short Markdown digest of Hacker News stories. Requires network access to the public Hacker News Algolia API. | no |
| `ResearchSquad` | Graph factory (`build(...)`, no `main` method) for a four-stage workflow (`coordinate` → `research` → `analyze` → `write`). `ResearchSquadTests` exercises it with mock agents. | no (with mock agents) |
| `MistralIntegrationDemo` | End-to-end with a real Mistral LLM | yes (`MISTRAL_API_KEY`) |
| `ClaudeResearchDemo` | End-to-end with Anthropic Claude: executor, coordinator, graph pipeline, conditional routing | yes (`ANTHROPIC_API_KEY`) |
| `playground.PlaygroundDemo` | Spring Boot web app exposing `@Bean Agent`s through the playground UI | no (offline agents) / yes (real LLM) |

## Playground

```bash
mvn -pl agentflow4j-samples exec:java \
    -Dexec.mainClass=io.github.datallmhub.agentflow4j.samples.playground.PlaygroundDemo
```

Open <http://localhost:8080/playground>, then pick an agent in the dropdown, chat, watch tokens stream in.
