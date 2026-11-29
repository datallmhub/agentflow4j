package io.github.datallmhub.agentflow4j.squad;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentEvent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.AgentUsage;
import io.github.datallmhub.agentflow4j.core.StateKey;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExecutorAgentTests {

    @Test
    void executeCallsChatClientAndReturnsText() {
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec spec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);
        when(chatClient.prompt()).thenReturn(spec);
        when(spec.system(anyString())).thenReturn(spec);
        when(spec.messages(any(java.util.List.class))).thenReturn(spec);
        when(spec.call()).thenReturn(call);
        when(call.chatResponse()).thenReturn(chatResponseWithUsage("answer", 12, 7));

        ExecutorAgent agent = ExecutorAgent.builder()
                .name("exec")
                .chatClient(chatClient)
                .systemPrompt("you are helpful")
                .build();

        AgentResult result = agent.execute(AgentContext.of("question"));
        assertThat(result.text()).isEqualTo("answer");
        assertThat(result.usage()).isEqualTo(new AgentUsage(12, 7, 19));
    }

    @Test
    void executeSkipsSystemPromptWhenBlank() {
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec spec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);
        when(chatClient.prompt()).thenReturn(spec);
        when(spec.messages(any(java.util.List.class))).thenReturn(spec);
        when(spec.call()).thenReturn(call);
        when(call.chatResponse()).thenReturn(chatResponseWithUsage("answer", 0, 0));

        ExecutorAgent agent = ExecutorAgent.builder()
                .chatClient(chatClient)
                .systemPrompt("")
                .build();

        assertThat(agent.execute(AgentContext.of("q")).text()).isEqualTo("answer");
    }

    @Test
    void executeReturnsZeroUsageWhenChatResponseHasEmptyUsage() {
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec spec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);
        ChatResponse response = ChatResponse.builder()
                .generations(java.util.List.of(new Generation(new AssistantMessage("plain"))))
                .build();
        when(chatClient.prompt()).thenReturn(spec);
        when(spec.messages(any(java.util.List.class))).thenReturn(spec);
        when(spec.call()).thenReturn(call);
        when(call.chatResponse()).thenReturn(response);

        ExecutorAgent agent = ExecutorAgent.builder()
                .chatClient(chatClient)
                .build();

        AgentResult r = agent.execute(AgentContext.of("q"));
        assertThat(r.text()).isEqualTo("plain");
        AgentUsage u = r.usage();
        assertThat(u == null || (u.promptTokens() == 0 && u.completionTokens() == 0)).isTrue();
    }

    private static ChatResponse chatResponseWithUsage(String text, int promptTokens, int completionTokens) {
        return ChatResponse.builder()
                .generations(java.util.List.of(new Generation(new AssistantMessage(text))))
                .metadata(ChatResponseMetadata.builder()
                        .usage(new DefaultUsage(promptTokens, completionTokens))
                        .build())
                .build();
    }

    @Test
    void executeStreamForwardsTokensAndEmitsCompletion() {
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec spec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);
        when(chatClient.prompt()).thenReturn(spec);
        when(spec.system(anyString())).thenReturn(spec);
        when(spec.messages(any(java.util.List.class))).thenReturn(spec);
        when(spec.stream()).thenReturn(streamSpec);
        when(streamSpec.chatResponse()).thenReturn(Flux.just(
                chatResponseWithUsage("hel", 0, 0), chatResponseWithUsage("lo", 12, 7)));

        ExecutorAgent agent = ExecutorAgent.builder()
                .chatClient(chatClient)
                .systemPrompt("s")
                .build();

        StepVerifier.create(agent.executeStream(AgentContext.of("q")))
                .expectNextMatches(e -> e instanceof AgentEvent.Token t && "hel".equals(t.chunk()))
                .expectNextMatches(e -> e instanceof AgentEvent.Token t && "lo".equals(t.chunk()))
                .expectNextMatches(e -> e instanceof AgentEvent.Completed c
                        && "hello".equals(c.result().text())
                        && new AgentUsage(12, 7, 19).equals(c.result().usage()))
                .verifyComplete();
    }

    @Test
    void builderRejectsNullChatClient() {
        assertThatThrownBy(() -> ExecutorAgent.builder().build())
                .isInstanceOf(NullPointerException.class);
    }

    public record Report(String topic, int priority) {}

    @Test
    void outputKeyPopulatesStructuredOutputAndStateUpdates() {
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec spec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);
        when(chatClient.prompt()).thenReturn(spec);
        when(spec.system(anyString())).thenReturn(spec);
        when(spec.messages(any(java.util.List.class))).thenReturn(spec);
        when(spec.call()).thenReturn(call);
        Report parsed = new Report("security", 8);
        when(call.responseEntity(Report.class))
                .thenReturn(new ResponseEntity<>(chatResponseWithUsage("{\"topic\":\"security\",\"priority\":8}", 5, 3), parsed));

        StateKey<Report> key = StateKey.of("report", Report.class);
        ExecutorAgent agent = ExecutorAgent.builder()
                .chatClient(chatClient)
                .systemPrompt("you produce JSON")
                .outputKey(key)
                .build();

        AgentResult r = agent.execute(AgentContext.of("go"));
        assertThat(r.structuredOutput()).isEqualTo(parsed);
        assertThat(r.stateUpdates()).containsEntry(key, parsed);
        assertThat(r.text()).isEqualTo("{\"topic\":\"security\",\"priority\":8}");
    }

    @Test
    void builderAcceptsVarargToolsAndListTools() {
        ChatClient chatClient = mock(ChatClient.class, Answers.RETURNS_DEEP_STUBS);
        ExecutorAgent agent = ExecutorAgent.builder()
                .chatClient(chatClient)
                .tools() // varargs zero
                .tools(java.util.List.of())
                .build();
        assertThat(agent.name()).isEqualTo("executor");
    }
}
