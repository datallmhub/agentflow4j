package io.github.datallmhub.agentflow4j.samples;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.StateKey;
import io.github.datallmhub.agentflow4j.graph.AgentGraph;
import io.github.datallmhub.agentflow4j.graph.AgentListener;
import io.github.datallmhub.agentflow4j.graph.Edge;
import io.github.datallmhub.agentflow4j.graph.RetryPolicy;
import io.github.datallmhub.agentflow4j.squad.CoordinatorAgent;
import io.github.datallmhub.agentflow4j.squad.ExecutorAgent;
import io.github.datallmhub.agentflow4j.squad.RoutingStrategy;
import io.github.datallmhub.agentflow4j.core.Agent;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * End-to-end integration test with Anthropic Claude.
 *
 * <p>Run with:
 * <pre>
 * ANTHROPIC_API_KEY=your-key mvn -pl agentflow4j-samples \
 *     spring-boot:run -Dspring-boot.run.mainClass=...ClaudeResearchDemo
 * </pre>
 *
 * <p>This validates 4 critical paths against Claude:
 * <ol>
 *   <li>ExecutorAgent &rarr; ChatClient &rarr; real Claude response</li>
 *   <li>CoordinatorAgent &rarr; LLM-driven routing to the correct executor</li>
 *   <li>AgentGraph &rarr; multi-step research pipeline with state propagation</li>
 *   <li>AgentGraph &rarr; conditional routing based on Claude output</li>
 * </ol>
 */
@SpringBootApplication
public class ClaudeResearchDemo implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(ClaudeResearchDemo.class);

    private final ChatClient chatClient;

    public ClaudeResearchDemo(ChatModel chatModel) {
        this.chatClient = ChatClient.builder(chatModel).build();
    }

    public static void main(String[] args) {
        String apiKey = System.getenv("ANTHROPIC_API_KEY");
        if (apiKey == null || apiKey.trim().isEmpty()) {
            log.error("\n\u274c ERROR: ANTHROPIC_API_KEY environment variable is not set.");
            log.error("Please export your Anthropic API key before running this demo:\n");
            log.error("export ANTHROPIC_API_KEY=\"your_key_here\"");
            log.error("mvn -pl agentflow4j-samples spring-boot:run "
                     + "-Dspring-boot.run.mainClass=\"io.github.datallmhub.agentflow4j.samples.ClaudeResearchDemo\"\n");
            System.exit(1);
        }

        SpringApplication app = new SpringApplication(ClaudeResearchDemo.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.run(args);
    }

    @Override
    public void run(String... args) {
        log.info("suite.start: suite={}", "ClaudeIntegrationTests");

        boolean allPassed = true;
        allPassed &= test1_singleExecutor();
        allPassed &= test2_coordinatorRouting();
        allPassed &= test3_graphPipeline();
        allPassed &= test4_conditionalRouting();

        if (allPassed) {
            log.info("suite.success: suite={} completed=true", "ClaudeIntegrationTests");
        } else {
            log.error("suite.failure: suite={} completed=false", "ClaudeIntegrationTests");
        }
    }

    // -----------------------------------------------------------------
    // Test 1: Single ExecutorAgent calls Claude, gets a response
    // -----------------------------------------------------------------
    private boolean test1_singleExecutor() {
        log.info("test.start: test={} agent={}", "singleExecutor", "summarizer");
        try {
            ExecutorAgent agent = ExecutorAgent.builder()
                    .name("summarizer")
                    .chatClient(chatClient)
                    .systemPrompt("You are a concise assistant. Answer in one sentence only.")
                    .build();

            log.info("agent.start: agent={} context={}", "summarizer", "What is event-driven architecture?");
            AgentResult result = agent.execute(
                    AgentContext.of("What is event-driven architecture?"));

            boolean ok = result.text() != null && !result.text().isBlank() && result.completed();
            log.info("agent.success: agent={} completed={} resultLength={}",
                    "summarizer", result.completed(),
                    result.text() != null ? result.text().length() : 0);
            return ok;
        } catch (Exception e) {
            log.error("agent.failure: agent={} test={}", "summarizer", "singleExecutor", e);
            return false;
        }
    }

    // -----------------------------------------------------------------
    // Test 2: CoordinatorAgent routes to the right executor
    // -----------------------------------------------------------------
    private boolean test2_coordinatorRouting() {
        log.info("test.start: test={} agent={}", "coordinatorRouting", "router");
        try {
            ExecutorAgent researcher = ExecutorAgent.builder()
                    .name("researcher")
                    .chatClient(chatClient)
                    .systemPrompt("You are a research analyst. Start your response with [RESEARCH].")
                    .build();

            ExecutorAgent writer = ExecutorAgent.builder()
                    .name("writer")
                    .chatClient(chatClient)
                    .systemPrompt("You are a technical writer. Start your response with [WRITER].")
                    .build();

            CoordinatorAgent coordinator = CoordinatorAgent.builder()
                    .name("router")
                    .executors(Map.of("researcher", researcher, "writer", writer))
                    .routingStrategy(RoutingStrategy.llmDriven(chatClient))
                    .build();

            log.info("agent.start: agent={} context={}", "router",
                    "Research and summarize the key benefits of event-driven microservices");
            AgentResult result = coordinator.execute(
                    AgentContext.of("Research and summarize the key benefits of event-driven microservices"));

            boolean ok = result.text() != null && !result.text().isBlank();
            log.info("agent.success: agent={} completed={} resultLength={}",
                    "router", ok, result.text() != null ? result.text().length() : 0);
            return ok;
        } catch (Exception e) {
            log.error("agent.failure: agent={} test={}", "router", "coordinatorRouting", e);
            return false;
        }
    }

    // -----------------------------------------------------------------
    // Test 3: AgentGraph - 3-step research pipeline with state
    // -----------------------------------------------------------------
    private boolean test3_graphPipeline() {
        log.info("test.start: test={} graph={}", "graphPipeline", "claude-research-pipeline");
        try {
            ExecutorAgent researcher = ExecutorAgent.builder()
                    .name("researcher")
                    .chatClient(chatClient)
                    .systemPrompt("Extract the main topic from the user message. "
                                + "Reply with ONLY the topic, nothing else.")
                    .build();

            ExecutorAgent analyzer = ExecutorAgent.builder()
                    .name("analyzer")
                    .chatClient(chatClient)
                    .systemPrompt("List 3 key facts about the topic mentioned in the conversation. Be concise.")
                    .build();

            ExecutorAgent writer = ExecutorAgent.builder()
                    .name("writer")
                    .chatClient(chatClient)
                    .systemPrompt("Write a 2-sentence summary based on the conversation so far.")
                    .build();

            Agent analyzerWithDelay = ctx -> {
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                return analyzer.execute(ctx);
            };

            Agent writerWithDelay = ctx -> {
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                return writer.execute(ctx);
            };

            AtomicInteger nodeCount = new AtomicInteger();
            AgentListener counter = new AgentListener() {
                @Override
                public void onNodeEnter(String g, String node, AgentContext ctx) {
                    nodeCount.incrementAndGet();
                }
            };

            AgentGraph graph = AgentGraph.builder()
                    .name("claude-research-pipeline")
                    .addNode("research", researcher)
                    .addNode("analyze", analyzerWithDelay)
                    .addNode("write", writerWithDelay)
                    .addEdge("research", "analyze")
                    .addEdge("analyze", "write")
                    .retryPolicy(RetryPolicy.once())
                    .listener(counter)
                    .build();

            AgentResult result = graph.invoke(
                    AgentContext.of("Explain how large language models are changing software development"));

            boolean ok = result.text() != null && nodeCount.get() == 3 && result.completed();
            log.info("test.success: test={} nodesVisited={} completed={}",
                    "graphPipeline", nodeCount.get(), result.completed());
            return ok;
        } catch (Exception e) {
            log.error("test.failure: test={}", "graphPipeline", e);
            return false;
        }
    }

    // -----------------------------------------------------------------
    // Test 4: Conditional routing - loop until quality approved
    // -----------------------------------------------------------------
    private boolean test4_conditionalRouting() {
        log.info("test.start: test={} graph={}", "conditionalRouting", "quality-loop");
        try {
            StateKey<Integer> ROUND = StateKey.of("round", Integer.class);
            AtomicInteger transitions = new AtomicInteger();

            ExecutorAgent checker = ExecutorAgent.builder()
                    .name("checker")
                    .chatClient(chatClient)
                    .systemPrompt("You are a quality checker. "
                                + "If this is the first round, reply with exactly: NEEDS_WORK. "
                                + "If previous messages mention NEEDS_WORK, reply with exactly: APPROVED.")
                    .build();

            Agent roundTracker = ctx -> {
                int round = ctx.get(ROUND) != null ? ctx.get(ROUND) + 1 : 1;
                log.info("custom.state: node={} stateRound={}", "checker", round);
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                AgentResult inner = checker.execute(ctx);
                return AgentResult.builder()
                        .text(inner.text())
                        .stateUpdates(Map.of(ROUND, round))
                        .completed(inner.completed())
                        .build();
            };

            Agent finisher = ctx -> {
                log.info("custom.state: node={} finishRound={}", "finisher", ctx.get(ROUND));
                return AgentResult.ofText("Quality check passed after " + ctx.get(ROUND) + " round(s).");
            };

            AgentListener transitionCounter = new AgentListener() {
                @Override
                public void onTransition(String g, String from, String to) {
                    transitions.incrementAndGet();
                }
            };

            AgentGraph graph = AgentGraph.builder()
                    .name("quality-loop")
                    .addNode("check", roundTracker)
                    .addNode("finish", finisher)
                    .addEdge(Edge.onResult("check",
                            (ctx, result) -> result.text() != null
                                    && result.text().toUpperCase().contains("NEEDS_WORK"),
                            "check"))
                    .addEdge("check", "finish")
                    .maxIterations(5)
                    .listener(transitionCounter)
                    .build();

            AgentResult result = graph.invoke(
                    AgentContext.of("Check the quality of this document."));

            boolean ok = result.text() != null && transitions.get() >= 1;
            log.info("test.success: test={} transitions={} resultLength={}",
                    "conditionalRouting", transitions.get(),
                    result.text() != null ? result.text().length() : 0);
            return ok;
        } catch (Exception e) {
            log.error("test.failure: test={}", "conditionalRouting", e);
            return false;
        }
    }
}
