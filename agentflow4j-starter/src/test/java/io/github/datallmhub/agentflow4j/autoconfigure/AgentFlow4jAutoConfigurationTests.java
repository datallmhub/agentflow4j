package io.github.datallmhub.agentflow4j.autoconfigure;

import com.jayway.jsonpath.JsonPath;
import io.github.datallmhub.agentflow4j.graph.AgentListener;
import io.github.datallmhub.agentflow4j.graph.ErrorPolicy;
import io.github.datallmhub.agentflow4j.squad.RoutingStrategy;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AgentFlow4jAutoConfigurationTests {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AgentFlow4jAutoConfiguration.class));

    @Test
    void registersFirstRoutingStrategyByDefault() {
        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(RoutingStrategy.class);
        });
    }

    @Test
    void disabledWhenPropertyFalse() {
        runner.withPropertyValues("agentflow4j.enabled=false")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(RoutingStrategy.class));
    }

    @Test
    void micrometerListenerRegisteredWhenRegistryPresent() {
        runner.withUserConfiguration(RegistryConfig.class)
                .run(ctx -> assertThat(ctx).hasSingleBean(AgentListener.class));
    }

    @Test
    void micrometerListenerDisabledByProperty() {
        runner.withUserConfiguration(RegistryConfig.class)
                .withPropertyValues("agentflow4j.observability.metrics=false")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(AgentListener.class));
    }

    @Test
    void llmDrivenRoutingUsesChatClientWhenAvailable() {
        runner.withUserConfiguration(ChatClientConfig.class)
                .withPropertyValues("agentflow4j.squad.default-routing-strategy=LLM_DRIVEN")
                .run(ctx -> assertThat(ctx).hasSingleBean(RoutingStrategy.class));
    }

    @Test
    void llmDrivenFallsBackToFirstWhenNoChatClient() {
        runner.withPropertyValues("agentflow4j.squad.default-routing-strategy=LLM_DRIVEN")
                .run(ctx -> assertThat(ctx).hasSingleBean(RoutingStrategy.class));
    }

    @Test
    void unusedPropertiesAreDeprecatedInGeneratedMetadata() throws IOException {
        try (InputStream metadata = AgentFlow4jProperties.class.getResourceAsStream(
                "/META-INF/spring-configuration-metadata.json")) {
            assertThat(metadata).isNotNull();
            var document = JsonPath.parse(metadata);
            for (String name : List.of("agentflow4j.default-error-policy", "agentflow4j.observability.events")) {
                List<String> reasons = document.read("$.properties[?(@.name == '" + name + "')].deprecation.reason");
                assertThat(reasons).as(name).singleElement()
                        .satisfies(reason -> assertThat(reason).contains("has no effect"));
            }
        }
    }

    @Test
    void acceptsUnusedPropertiesForBackwardCompatibility() {
        runner.withPropertyValues(
                "agentflow4j.default-error-policy=SKIP_NODE",
                "agentflow4j.observability.events=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    AgentFlow4jProperties props = ctx.getBean(AgentFlow4jProperties.class);
                    assertThat(props.getDefaultErrorPolicy()).isEqualTo(ErrorPolicy.SKIP_NODE);
                    assertThat(props.getObservability().isEvents()).isFalse();
                });
    }

    @Test
    void propertiesGettersAndSettersCoverAllFields() {
        AgentFlow4jProperties props = new AgentFlow4jProperties();
        props.setEnabled(false);
        props.setDefaultErrorPolicy(ErrorPolicy.SKIP_NODE);
        props.getObservability().setMetrics(false);
        props.getObservability().setEvents(false);
        props.getSquad().setDefaultRoutingStrategy(
                AgentFlow4jProperties.Squad.DefaultRoutingStrategy.LLM_DRIVEN);

        assertThat(props.isEnabled()).isFalse();
        assertThat(props.getDefaultErrorPolicy()).isEqualTo(ErrorPolicy.SKIP_NODE);
        assertThat(props.getObservability().isMetrics()).isFalse();
        assertThat(props.getObservability().isEvents()).isFalse();
        assertThat(props.getSquad().getDefaultRoutingStrategy())
                .isEqualTo(AgentFlow4jProperties.Squad.DefaultRoutingStrategy.LLM_DRIVEN);
    }

    @Configuration
    static class RegistryConfig {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    @Configuration
    static class ChatClientConfig {
        @Bean
        ChatClient chatClient() {
            return mock(ChatClient.class, Answers.RETURNS_DEEP_STUBS);
        }
    }
}
