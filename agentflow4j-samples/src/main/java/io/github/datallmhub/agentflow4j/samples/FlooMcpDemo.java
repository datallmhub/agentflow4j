package io.github.datallmhub.agentflow4j.samples;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.squad.ExecutorAgent;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import java.util.Properties;

/**
 * Worked example: govern the remote Floo MCP server's tools with an
 * {@link ExecutorAgent}.
 *
 * <p>Floo builds and runs production web apps for agents: hosting, Postgres,
 * auth, scheduled jobs and storage, managed through its MCP server. This demo
 * connects Spring AI's MCP client to that server over Streamable HTTP and
 * hands the resulting {@link ToolCallbackProvider} to the executor with
 * {@code toolProviders(...)}, so every Floo tool call goes through the same
 * {@code ToolPolicy}, audit and lifecycle hooks as any other tool (see
 * {@code docs/mcp.md}). The tools are deliberately not registered on the
 * {@code ChatClient}, where they would bypass that governance.
 *
 * <p>Run with a Floo API key and the samples' chat-model key:
 * <pre>
 * export FLOO_KEY=your-floo-api-key
 * export MISTRAL_API_KEY=your-mistral-api-key
 * mvn -pl agentflow4j-samples exec:java \
 *     -Dexec.mainClass="io.github.datallmhub.agentflow4j.samples.FlooMcpDemo"
 * </pre>
 *
 * <p>The MCP connection is configured in {@link #main(String[])} rather than
 * the shared {@code application.yml}, so the other samples do not try to
 * connect to Floo at startup. In your own application the equivalent config
 * is:
 * <pre>
 * spring:
 *   ai:
 *     mcp:
 *       client:
 *         type: SYNC
 *         streamable-http:
 *           connections:
 *             floo:
 *               url: https://api.getfloo.com
 *               endpoint: /mcp
 * </pre>
 */
@SpringBootApplication
public class FlooMcpDemo implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(FlooMcpDemo.class);

    /** Set only by this demo's {@code main}, so the runner stays inert when
     *  another sample's component scan picks this class up. */
    private static final String ENABLED_PROPERTY = "floo.demo.enabled";

    private final ChatClient chatClient;
    private final ToolCallbackProvider mcpTools;

    public FlooMcpDemo(ChatModel chatModel, ObjectProvider<ToolCallbackProvider> mcpTools) {
        this.chatClient = ChatClient.builder(chatModel).build();
        // Optional so other samples, whose component scan sees this class but
        // configure no MCP connection, still start without a provider bean.
        this.mcpTools = mcpTools.getIfAvailable();
    }

    /**
     * Sends the Floo API key as a bearer token. The MCP connection properties
     * carry no headers, so the key goes in a request customizer; it is read
     * from the {@code FLOO_KEY} environment variable and never persisted.
     * The empty default keeps other samples starting without a Floo key.
     */
    @Bean
    McpSyncHttpClientRequestCustomizer flooAuth(@Value("${FLOO_KEY:}") String apiKey) {
        return (builder, method, endpoint, body, context) -> {
            if (!apiKey.isBlank() && endpoint.toString().startsWith("https://api.getfloo.com")) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
        };
    }

    public static void main(String[] args) {
        for (String required : new String[] {"FLOO_KEY", "MISTRAL_API_KEY"}) {
            String value = System.getenv(required);
            if (value == null || value.isBlank()) {
                log.error("{} environment variable is not set; export it before running this demo.", required);
                System.exit(1);
            }
        }
        System.setProperty(ENABLED_PROPERTY, "true");

        Properties defaults = new Properties();
        defaults.put("spring.ai.mcp.client.type", "SYNC");
        defaults.put("spring.ai.mcp.client.streamable-http.connections.floo.url", "https://api.getfloo.com");
        defaults.put("spring.ai.mcp.client.streamable-http.connections.floo.endpoint", "/mcp");

        SpringApplication app = new SpringApplication(FlooMcpDemo.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setDefaultProperties(defaults);
        app.run(args);
    }

    @Override
    public void run(String... args) {
        if (!Boolean.getBoolean(ENABLED_PROPERTY)) {
            return;
        }
        if (mcpTools == null) {
            log.error("No ToolCallbackProvider bean: is spring-ai-starter-mcp-client on the classpath?");
            return;
        }
        log.info("Floo MCP tools available: {}", mcpTools.getToolCallbacks().length);

        ExecutorAgent agent = ExecutorAgent.builder()
                .name("floo-operator")
                .chatClient(chatClient)
                .toolProviders(mcpTools)
                .systemPrompt("You operate the user's Floo account through the Floo MCP tools. "
                        + "Prefer read-only tools unless the user explicitly asks for a change.")
                .build();

        AgentResult result = agent.execute(AgentContext.of(
                "Use the Floo tools to list the apps in my Floo account and summarise what you find."));
        log.info("agent.success: completed={} result={}", result.completed(), result.text());
    }
}
