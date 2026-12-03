package io.github.datallmhub.agentflow4j.squad;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentEvent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.graph.AgentGraph;
import io.github.datallmhub.agentflow4j.graph.AgentListener;
import io.github.datallmhub.agentflow4j.graph.ApprovalGrant;
import io.github.datallmhub.agentflow4j.graph.ApprovalRequest;
import io.github.datallmhub.agentflow4j.graph.InMemoryCheckpointStore;
import io.github.datallmhub.agentflow4j.graph.InMemoryRunLogStore;
import io.github.datallmhub.agentflow4j.graph.ResumeOptions;
import io.github.datallmhub.agentflow4j.graph.RunEventType;
import io.github.datallmhub.agentflow4j.graph.RunOptions;
import io.github.datallmhub.agentflow4j.graph.ToolApprovalRequest;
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
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A {@link ToolPolicy} that asks for an approval pauses the run before the
 * tool runs, and the run continues once the tool is approved.
 */
class ToolApprovalTests {

    private static final String REFUND = "refund_order";

    private final AtomicInteger refunds = new AtomicInteger();

    private ExecutorAgent.Builder supportAgent(String arguments) {
        return ExecutorAgent.builder()
                .name("support")
                .chatClient(ChatClient.create(new ModelCalling(REFUND, arguments)))
                .tools(tool(REFUND, refunds))
                .toolPolicy(ToolPolicy.requireApprovalFor(REFUND));
    }

    @Test
    void aToolHeldForApprovalDoesNotRunAndEndsTheTurnWithAnInterrupt() {
        ExecutorAgent agent = supportAgent("{\"orderId\":\"42\",\"cardToken\":\"tok_1\"}")
                .toolCallRedactor(ToolCallRedactor.maskingArguments("token"))
                .build();

        AgentResult result = agent.execute(AgentContext.of("refund order 42"));

        assertThat(refunds).hasValue(0);
        assertThat(result.isInterrupted()).isTrue();
        assertThat(result.completed()).isFalse();
        assertThat(result.interrupt().reason()).isEqualTo("tool.approval.required:refund_order");
        assertThat(result.interrupt().payload()).isInstanceOfSatisfying(ToolApprovalRequest.class, request -> {
            assertThat(request.toolName()).isEqualTo(REFUND);
            assertThat(request.arguments()).containsEntry("orderId", "42").containsEntry("cardToken", "***");
            assertThat(request.reason()).contains(REFUND);
        });
        assertThat(result.toolCalls()).singleElement().satisfies(call -> assertThat(call.success()).isFalse());
    }

    @Test
    void anApprovedToolRuns() {
        ExecutorAgent agent = supportAgent("{\"orderId\":\"42\"}").build();
        AgentContext approved = AgentContext.of("refund order 42")
                .with(ToolPolicy.APPROVED_TOOLS_KEY, java.util.Set.of(REFUND));

        AgentResult result = agent.execute(approved);

        assertThat(refunds).hasValue(1);
        assertThat(result.isInterrupted()).isFalse();
        assertThat(result.text()).isEqualTo("done");
    }

    @Test
    void aStreamEndsWithTheSameInterrupt() {
        ExecutorAgent agent = supportAgent("{\"orderId\":\"42\"}").build();

        List<AgentEvent> events = agent.executeStream(AgentContext.of("refund order 42")).collectList().block();

        assertThat(refunds).hasValue(0);
        assertThat(events.get(events.size() - 1)).isInstanceOfSatisfying(AgentEvent.Completed.class,
                completed -> assertThat(completed.result().interrupt().reason())
                        .isEqualTo("tool.approval.required:refund_order"));
    }

    @Test
    void onlyTheCallsThePolicySelectsWaitForAnApproval() {
        ToolPolicy aboveOneThousand = ToolPolicy.requireApprovalWhen(
                (name, args) -> args.get("amount") instanceof Number amount && amount.doubleValue() > 1000,
                "a refund above 1000 needs a manager");
        ExecutorAgent small = supportAgent("{\"amount\":50}").toolPolicy(aboveOneThousand).build();
        ExecutorAgent large = supportAgent("{\"amount\":5000}").toolPolicy(aboveOneThousand).build();

        assertThat(small.execute(AgentContext.of("refund")).isInterrupted()).isFalse();
        assertThat(refunds).hasValue(1);

        AgentResult held = large.execute(AgentContext.of("refund"));
        assertThat(refunds).hasValue(1);
        assertThat(((ToolApprovalRequest) held.interrupt().payload()).reason())
                .isEqualTo("a refund above 1000 needs a manager");
    }

    @Test
    void aGraphPausesOnTheToolAndResumesOnceItIsApproved() {
        List<ApprovalRequest> asked = new CopyOnWriteArrayList<>();
        List<ApprovalGrant> granted = new CopyOnWriteArrayList<>();
        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        AgentGraph graph = AgentGraph.builder()
                .addNode("support", supportAgent("{\"orderId\":\"42\"}").build())
                .checkpointStore(store)
                .runLog(new InMemoryRunLogStore())
                .listener(new AgentListener() {
                    @Override
                    public void onApprovalRequired(String graphName, ApprovalRequest request) {
                        asked.add(request);
                    }

                    @Override
                    public void onApprovalGranted(String graphName, ApprovalGrant grant) {
                        granted.add(grant);
                    }
                })
                .build();

        AgentResult paused = graph.invoke(AgentContext.of("refund order 42"), RunOptions.ofRunId("run-t"));

        assertThat(paused.isInterrupted()).isTrue();
        assertThat(refunds).hasValue(0);
        assertThat(store.load("run-t")).isPresent();
        assertThat(asked).singleElement().satisfies(request -> {
            assertThat(request.nodeName()).isEqualTo("support");
            assertThat(request.reason()).contains("tool 'refund_order' requires approval");
        });

        AgentResult done = graph.resume("run-t", ResumeOptions.ofToolApproval(REFUND).approvedBy("alice"));

        assertThat(done.text()).isEqualTo("done");
        assertThat(refunds).hasValue(1);
        assertThat(granted).containsExactly(ApprovalGrant.ofTool("run-t", REFUND, "alice"));
        assertThat(graph.runLog("run-t").stream()
                .filter(e -> e.type() == RunEventType.APPROVAL_REQUIRED || e.type() == RunEventType.APPROVAL_GRANTED)
                .map(e -> e.type() + ": " + e.detail()))
                .containsExactly(
                        "APPROVAL_REQUIRED: tool 'refund_order' requires approval: tool 'refund_order' requires human approval",
                        "APPROVAL_GRANTED: tool refund_order approved by alice");
        assertThat(store.load("run-t")).isEmpty();
    }

    @Test
    void aVerifierCanRefuseTheApprovalOfATool() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("support", supportAgent("{\"orderId\":\"42\"}").build())
                .checkpointStore(new InMemoryCheckpointStore())
                .approvalVerifier(grant -> {
                    if (grant.isForTool() && !"alice".equals(grant.approver())) {
                        throw new SecurityException(grant.approver() + " may not approve " + grant.toolName());
                    }
                })
                .build();
        graph.invoke(AgentContext.of("refund order 42"), RunOptions.ofRunId("run-v"));

        assertThatThrownBy(() -> graph.resume("run-v", ResumeOptions.ofToolApproval(REFUND).approvedBy("mallory")))
                .isInstanceOf(SecurityException.class)
                .hasMessage("mallory may not approve refund_order");
        assertThat(refunds).hasValue(0);

        assertThat(graph.resume("run-v", ResumeOptions.ofToolApproval(REFUND).approvedBy("alice")).text())
                .isEqualTo("done");
        assertThat(refunds).hasValue(1);
    }

    private static ToolCallback tool(String name, AtomicInteger calls) {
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
                calls.incrementAndGet();
                return name + " ok";
            }
        };
    }

    /**
     * Stands in for a provider model with internal tool execution: it asks for
     * one tool, lets Spring AI's {@link ToolCallingManager} run it as a real
     * provider does, then answers "done".
     */
    private static final class ModelCalling implements ChatModel {

        private final String toolName;
        private final String arguments;

        ModelCalling(String toolName, String arguments) {
            this.toolName = toolName;
            this.arguments = arguments;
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
            AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("call-1", "function", toolName, arguments);
            // Anonymous subclass: this constructor is public in Spring AI 1.0 and protected from 1.1.
            AssistantMessage withToolCall = new AssistantMessage("", Map.of(), List.of(call), List.of()) { };
            ToolCallingManager.builder().build()
                    .executeToolCalls(prompt, new ChatResponse(List.of(new Generation(withToolCall))));
            return new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(call(prompt)));
        }
    }
}
