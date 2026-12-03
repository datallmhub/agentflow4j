package io.github.datallmhub.agentflow4j.squad;

import java.util.List;
import java.util.Map;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.graph.ToolPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CVE-2026-59318: up to Spring AI 1.1.x the tool-calling manager runs a tool
 * the model asks for even when the request did not offer it, as long as its
 * resolver knows the name. Such a tool was never wrapped by the
 * {@link ExecutorAgent}, so the {@link ToolPolicy} does not see the call.
 * This pins the mitigation, a resolver that knows nothing, on every Spring AI
 * line the build runs against.
 */
class ToolResolutionFallbackTests {

    private static final ToolCallbackResolver KNOWS_NOTHING = toolName -> null;

    @Test
    void aToolTheAgentDoesNotOfferFailsTheRunWhenTheResolverKnowsNothing() {
        ExecutorAgent agent = ExecutorAgent.builder()
                .chatClient(ChatClient.create(new ModelAskingFor("refund_order", KNOWS_NOTHING)))
                .tools(tool("lookup_order"))
                .toolPolicy(ToolPolicy.allowList("lookup_order"))
                .build();

        assertThatThrownBy(() -> agent.execute(AgentContext.of("refund order 42")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refund_order");
    }

    @Test
    void toolsDeclaredOnTheChatClientAreRefusedWhenTheAgentAsksForIt() {
        ChatClient withItsOwnTool = ChatClient.builder(new ModelAskingFor("lookup_order", KNOWS_NOTHING))
                .defaultToolCallbacks(tool("refund_order"))
                .build();
        ExecutorAgent agent = ExecutorAgent.builder()
                .name("support")
                .chatClient(withItsOwnTool)
                .tools(tool("lookup_order"))
                .toolPolicy(ToolPolicy.allowList("lookup_order"))
                .rejectUngovernedTools(true)
                .build();

        assertThatThrownBy(() -> agent.execute(AgentContext.of("refund order 42")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refund_order")
                .hasMessageContaining("support");
    }

    @Test
    void toolsDeclaredOnTheChatClientStillRunByDefault() {
        ChatClient withItsOwnTool = ChatClient.builder(new ModelAskingFor("refund_order", KNOWS_NOTHING))
                .defaultToolCallbacks(tool("refund_order"))
                .build();
        ExecutorAgent agent = ExecutorAgent.builder()
                .chatClient(withItsOwnTool)
                .tools(tool("lookup_order"))
                .toolPolicy(ToolPolicy.allowList("lookup_order"))
                .build();

        // The limit of G-01: the policy never sees "refund_order", and the record does not either.
        org.assertj.core.api.Assertions.assertThat(agent.execute(AgentContext.of("refund order 42")).toolCalls())
                .isEmpty();
    }

    private static ToolCallback tool(String name) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description(name).inputSchema("{}").build();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return ToolMetadata.builder().build();
            }

            @Override
            public String call(String toolInput) {
                return name + " ok";
            }
        };
    }

    /**
     * Stands in for a provider model with internal tool execution whose answer
     * names one tool, whether or not the request offered it: what a prompt
     * injection can make a real model do.
     */
    private static final class ModelAskingFor implements ChatModel {

        private final String toolName;
        private final ToolCallingManager toolCallingManager;

        ModelAskingFor(String toolName, ToolCallbackResolver resolver) {
            this.toolName = toolName;
            this.toolCallingManager = ToolCallingManager.builder().toolCallbackResolver(resolver).build();
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return ToolCallingChatOptions.builder().build();
        }

        // Spring AI 2 reads the model options through this method; it does not exist on 1.x, hence no @Override.
        public ChatOptions getOptions() {
            return getDefaultOptions();
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("call-1", "function", toolName,
                    "{\"orderId\":\"42\"}");
            // Anonymous subclass: this constructor is public in Spring AI 1.0 and protected from 1.1.
            AssistantMessage withToolCall = new AssistantMessage("", Map.of(), List.of(call), List.of()) { };
            toolCallingManager.executeToolCalls(prompt, new ChatResponse(List.of(new Generation(withToolCall))));
            return new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
        }
    }
}
