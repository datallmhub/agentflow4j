package io.github.datallmhub.agentflow4j.squad;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentEvent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.AgentUsage;
import io.github.datallmhub.agentflow4j.core.InterruptRequest;
import io.github.datallmhub.agentflow4j.core.StateKey;
import io.github.datallmhub.agentflow4j.core.ToolCallRecord;
import io.github.datallmhub.agentflow4j.graph.ToolApprovalRequest;
import io.github.datallmhub.agentflow4j.graph.ToolApprovalRequiredException;
import io.github.datallmhub.agentflow4j.graph.ToolPolicy;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.DefaultChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

public final class ExecutorAgent implements Agent {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ExecutorAgent.class);

    private final String name;
    private final ChatClient chatClient;
    private final String systemPrompt;
    private final List<ToolCallback> tools;
    private final List<ToolCallbackProvider> toolProviders;
    private final ToolPolicy toolPolicy;
    @Nullable private final StateKey<?> outputKey;
    private final boolean rejectUngovernedTools;
    private final ToolCallRedactor toolCallRedactor;
    private final AtomicBoolean ungovernedToolsReported = new AtomicBoolean();

    private ExecutorAgent(Builder b) {
        this.name = b.name;
        this.chatClient = Objects.requireNonNull(b.chatClient, "chatClient");
        this.systemPrompt = b.systemPrompt;
        this.tools = List.copyOf(b.tools);
        this.toolProviders = List.copyOf(b.toolProviders);
        this.toolPolicy = b.toolPolicy;
        this.outputKey = b.outputKey;
        this.rejectUngovernedTools = b.rejectUngovernedTools;
        this.toolCallRedactor = b.toolCallRedactor;
    }

    public static Builder builder() {
        return new Builder();
    }

    public String name() {
        return name;
    }

    @Override
    public AgentResult execute(AgentContext context) {
        log.info("executor.run: executor={}", name);
        ToolCallCollector collector = new ToolCallCollector();
        try {
            ChatClient.CallResponseSpec call = buildSpec(context, collector).call();
            ChatResponse response;
            Object entity;
            if (outputKey != null) {
                ResponseEntity<ChatResponse, ?> typed = call.responseEntity(outputKey.type());
                response = typed.getResponse();
                entity = typed.getEntity();
            } else {
                response = call.chatResponse();
                entity = null;
            }
            String content = response != null && response.getResult() != null
                    && response.getResult().getOutput() != null
                            ? response.getResult().getOutput().getText()
                            : null;
            AgentResult.Builder rb = AgentResult.builder()
                    .text(content)
                    .toolCalls(collector.snapshot())
                    .completed(true)
                    .usage(extractUsage(response));
            if (entity != null) {
                rb.structuredOutput(entity).stateUpdates(stateUpdateFor(entity));
            }
            return rb.build();
        } catch (Throwable t) {
            ToolApprovalRequiredException held = ToolApprovalRequiredException.findIn(t);
            if (held != null) {
                log.info("executor.tool.approval.required: executor={} tool={}", name, held.request().toolName());
                return pausedFor(held, collector);
            }
            log.error("executor.failure: executor={}", name, t);
            throw t;
        }
    }

    /**
     * The policy holds a tool back until a human approves it: the turn ends
     * here and the run pauses, with what the tool was about to do as payload.
     */
    private AgentResult pausedFor(ToolApprovalRequiredException held, ToolCallCollector collector) {
        ToolApprovalRequest asked = held.request();
        // What is shown to the approver goes through the redactor, like the record of the call.
        Map<String, Object> shown = toolCallRedactor.redact(
                new ToolCallRecord(0, asked.toolName(), asked.arguments(), null, null, 0L)).arguments();
        return AgentResult.builder()
                .toolCalls(collector.snapshot())
                .completed(false)
                .interrupt(new InterruptRequest(ToolApprovalRequest.interruptReason(asked.toolName()),
                        new ToolApprovalRequest(asked.toolName(), shown, asked.reason())))
                .build();
    }

    private Map<StateKey<?>, Object> stateUpdateFor(Object entity) {
        return outputKey == null ? Map.of() : Map.of(outputKey, entity);
    }

    @Nullable
    private static AgentUsage extractUsage(@Nullable ChatResponse response) {
        if (response == null || response.getMetadata() == null) {
            return null;
        }
        Usage usage = response.getMetadata().getUsage();
        if (usage == null) {
            return null;
        }
        Integer prompt = usage.getPromptTokens();
        Integer completion = usage.getCompletionTokens();
        Integer total = usage.getTotalTokens();
        long p = prompt == null ? 0L : prompt.longValue();
        long c = completion == null ? 0L : completion.longValue();
        long t = total == null ? p + c : total.longValue();
        return new AgentUsage(p, c, t);
    }

    @Override
    public Flux<AgentEvent> executeStream(AgentContext context) {
        StringBuilder buffer = new StringBuilder();
        AtomicReference<AgentUsage> usage = new AtomicReference<>();
        AtomicReference<ToolApprovalRequiredException> held = new AtomicReference<>();
        Sinks.Many<AgentEvent> toolEvents = Sinks.many().multicast().onBackpressureBuffer();
        ToolCallCollector collector = new ToolCallCollector(evt -> toolEvents.tryEmitNext(evt));
        Flux<AgentEvent> tokens = buildSpec(context, collector).stream()
                .chatResponse()
                .<AgentEvent>handle((chunk, sink) -> {
                    // Providers report usage on the last chunk, or cumulatively on each one.
                    AgentUsage reported = extractUsage(chunk);
                    if (reported != null && (usage.get() == null || reported.totalTokens() > 0)) {
                        usage.set(reported);
                    }
                    String text = chunk.getResult() != null && chunk.getResult().getOutput() != null
                            ? chunk.getResult().getOutput().getText()
                            : null;
                    if (text != null && !text.isEmpty()) {
                        buffer.append(text);
                        sink.next(AgentEvent.token(text));
                    }
                })
                .onErrorResume(failure -> {
                    ToolApprovalRequiredException approval = ToolApprovalRequiredException.findIn(failure);
                    if (approval == null) {
                        return Flux.error(failure);
                    }
                    held.set(approval);
                    return Flux.empty();
                })
                .doOnTerminate(toolEvents::tryEmitComplete);
        Mono<AgentEvent> completion = Mono.fromSupplier(() -> AgentEvent.completed(
                held.get() != null
                        ? pausedFor(held.get(), collector)
                        : AgentResult.builder()
                                .text(buffer.toString())
                                .toolCalls(collector.snapshot())
                                .completed(true)
                                .usage(usage.get())
                                .build()));
        return Flux.merge(tokens, toolEvents.asFlux()).concatWith(completion);
    }

    private ChatClient.ChatClientRequestSpec buildSpec(AgentContext context, ToolCallCollector collector) {
        ChatClient.ChatClientRequestSpec spec = chatClient.prompt();
        checkUngovernedTools(spec);
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            spec = spec.system(systemPrompt);
        }
        if (!context.messages().isEmpty()) {
            spec = spec.messages(ensureSafeMessageOrder(context.messages()));
        }
        List<ToolCallback> resolved = resolveTools();
        Set<String> approved = context.get(ToolPolicy.APPROVED_TOOLS_KEY);
        Set<String> approvedTools = approved == null ? Set.of() : approved;
        if (!resolved.isEmpty()) {
            ToolCallback[] wrapped = new ToolCallback[resolved.size()];
            for (int i = 0; i < resolved.size(); i++) {
                ToolCallback tool = resolved.get(i);
                if (toolPolicy != ToolPolicy.ALLOW_ALL) {
                    tool = new PolicyToolCallback(tool, toolPolicy, approvedTools);
                }
                wrapped[i] = new RecordingToolCallback(tool, collector, toolCallRedactor);
            }
            spec = spec.toolCallbacks(wrapped);
        }
        return spec;
    }

    /**
     * Tools the {@link ChatClient} brings by itself were never wrapped by this
     * agent: they skip the {@link ToolPolicy} and the tool-call record. With a
     * policy in place that is reported once, or refused when the agent was
     * built with {@link Builder#rejectUngovernedTools(boolean)}.
     */
    private void checkUngovernedTools(ChatClient.ChatClientRequestSpec spec) {
        if (!rejectUngovernedTools && toolPolicy == ToolPolicy.ALLOW_ALL) {
            return;
        }
        List<String> ungoverned = toolsOfTheChatClient(spec);
        if (ungoverned.isEmpty()) {
            return;
        }
        if (rejectUngovernedTools) {
            throw new IllegalStateException("The ChatClient of executor '" + name + "' declares tools "
                    + ungoverned + " that skip its ToolPolicy and its tool-call record:"
                    + " register them on the ExecutorAgent instead");
        }
        if (ungovernedToolsReported.compareAndSet(false, true)) {
            log.warn("executor.tools.ungoverned: executor={} tools={} declared on the ChatClient skip the"
                    + " ToolPolicy and the tool-call record", name, ungoverned);
        }
    }

    /** Empty when the request is not Spring AI's own implementation, a test double for instance. */
    private static List<String> toolsOfTheChatClient(ChatClient.ChatClientRequestSpec spec) {
        if (!(spec instanceof DefaultChatClient.DefaultChatClientRequestSpec defaults)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (ToolCallback tool : defaults.getToolCallbacks()) {
            names.add(tool.getToolDefinition().name());
        }
        // Which of these two accessors exists depends on the Spring AI line.
        for (Object toolName : listFrom(defaults, "getToolNames")) {
            names.add(String.valueOf(toolName));
        }
        for (Object provider : listFrom(defaults, "getToolCallbackProviders")) {
            if (provider instanceof ToolCallbackProvider toolProvider) {
                for (ToolCallback tool : toolProvider.getToolCallbacks()) {
                    names.add(tool.getToolDefinition().name());
                }
            }
        }
        return names;
    }

    private static List<?> listFrom(Object target, String accessor) {
        try {
            Object value = target.getClass().getMethod(accessor).invoke(target);
            return value instanceof List<?> list ? list : List.of();
        }
        catch (ReflectiveOperationException absentOnThisLine) {
            return List.of();
        }
    }

    /**
     * Providers are queried on every run rather than once at build time: an
     * MCP server may add or remove tools while the application is running.
     */
    private List<ToolCallback> resolveTools() {
        if (toolProviders.isEmpty()) {
            return tools;
        }
        List<ToolCallback> all = new ArrayList<>(tools);
        for (ToolCallbackProvider provider : toolProviders) {
            all.addAll(List.of(provider.getToolCallbacks()));
        }
        return all;
    }

    private List<org.springframework.ai.chat.messages.Message> ensureSafeMessageOrder(
            List<org.springframework.ai.chat.messages.Message> messages) {
        if (messages.isEmpty()) {
            return messages;
        }
        org.springframework.ai.chat.messages.Message last = messages.get(messages.size() - 1);
        if (last instanceof org.springframework.ai.chat.messages.AssistantMessage) {
            List<org.springframework.ai.chat.messages.Message> safe = new ArrayList<>(messages);
            safe.add(new org.springframework.ai.chat.messages.UserMessage("Proceed."));
            return safe;
        }
        return messages;
    }

    public static final class Builder {
        private String name = "executor";
        private ChatClient chatClient;
        private String systemPrompt;
        private final List<ToolCallback> tools = new ArrayList<>();
        private final List<ToolCallbackProvider> toolProviders = new ArrayList<>();
        private ToolPolicy toolPolicy = ToolPolicy.ALLOW_ALL;
        @Nullable private StateKey<?> outputKey;
        private boolean rejectUngovernedTools;
        private ToolCallRedactor toolCallRedactor = ToolCallRedactor.NONE;

        public Builder name(String name) {
            this.name = Objects.requireNonNull(name, "name");
            return this;
        }

        public Builder chatClient(ChatClient chatClient) {
            this.chatClient = chatClient;
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder tools(ToolCallback... tools) {
            if (tools != null) {
                for (ToolCallback t : tools) {
                    this.tools.add(Objects.requireNonNull(t, "tool"));
                }
            }
            return this;
        }

        public Builder tools(List<ToolCallback> tools) {
            if (tools != null) {
                tools.forEach(t -> this.tools.add(Objects.requireNonNull(t, "tool")));
            }
            return this;
        }

        /**
         * Registers tool providers, such as Spring AI's
         * {@code SyncMcpToolCallbackProvider}, whose tools go through the
         * {@link ToolPolicy} and the tool-call audit like any other tool.
         * Tools registered on the {@link ChatClient} itself (for example via
         * {@code defaultToolCallbacks}) bypass both.
         */
        public Builder toolProviders(ToolCallbackProvider... providers) {
            if (providers != null) {
                for (ToolCallbackProvider p : providers) {
                    this.toolProviders.add(Objects.requireNonNull(p, "provider"));
                }
            }
            return this;
        }

        public Builder outputKey(StateKey<?> outputKey) {
            this.outputKey = outputKey;
            return this;
        }

        public Builder toolPolicy(ToolPolicy toolPolicy) {
            this.toolPolicy = Objects.requireNonNull(toolPolicy, "toolPolicy");
            return this;
        }

        /**
         * Refuses to run when the {@link ChatClient} declares tools of its own,
         * {@code defaultToolCallbacks} for instance: those skip the
         * {@link ToolPolicy} and the tool-call record. Without this option the
         * agent only logs a warning, and only when a policy is set.
         */
        @io.github.datallmhub.agentflow4j.core.Experimental
        public Builder rejectUngovernedTools(boolean reject) {
            this.rejectUngovernedTools = reject;
            return this;
        }

        /**
         * Rewrites what is recorded of each tool call, to keep a secret or a
         * personal detail out of results, listeners and stream events: see
         * {@link ToolCallRedactor}. Nothing is masked by default.
         */
        @io.github.datallmhub.agentflow4j.core.Experimental
        public Builder toolCallRedactor(ToolCallRedactor redactor) {
            this.toolCallRedactor = Objects.requireNonNull(redactor, "redactor");
            return this;
        }

        public ExecutorAgent build() {
            return new ExecutorAgent(this);
        }
    }
}
