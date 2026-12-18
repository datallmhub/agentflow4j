package io.github.datallmhub.agentflow4j.autoconfigure;

import com.jayway.jsonpath.JsonPath;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.graph.AgentListener;
import io.github.datallmhub.agentflow4j.graph.BudgetPolicy;
import io.github.datallmhub.agentflow4j.graph.CostEstimator;
import io.github.datallmhub.agentflow4j.graph.CostMeter;
import io.github.datallmhub.agentflow4j.graph.ErrorPolicy;
import io.github.datallmhub.agentflow4j.graph.HierarchicalBudgetPolicy;
import io.github.datallmhub.agentflow4j.squad.RoutingStrategy;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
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

    @Test
    void budgetPolicyAbsentWhenNoLimitConfigured() {
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(BudgetPolicy.class));
    }

    @Test
    void budgetPolicyFailsWhenLimitConfiguredWithoutCostMeterBean() {
        runner.withPropertyValues("agentflow4j.budget.per-run=2.00")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("CostMeter");
                });
    }

    @Test
    void budgetPolicyFailsWhenPerCallConfiguredWithoutCostEstimatorBean() {
        runner.withUserConfiguration(CostMeterConfig.class)
                .withPropertyValues("agentflow4j.budget.per-call=0.05")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("CostEstimator");
                });
    }

    @Test
    void negativeBudgetLimitFailsAtStartup() {
        runner.withUserConfiguration(CostMeterConfig.class)
                .withPropertyValues("agentflow4j.budget.per-run=-1")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class);
                });
    }

    @Test
    void severalUserDefinedBudgetPoliciesNeedNoCostBeans() {
        runner.withBean("first", BudgetPolicy.class, () -> BudgetPolicy.NOOP)
                .withBean("second", BudgetPolicy.class, () -> BudgetPolicy.NOOP)
                .withPropertyValues("agentflow4j.budget.per-call=0.05")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void budgetPolicyRegisteredWhenOnlyPerRunConfigured() {
        runner.withUserConfiguration(CostMeterConfig.class)
                .withPropertyValues("agentflow4j.budget.per-run=2.00")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(BudgetPolicy.class);
                    BudgetPolicy policy = ctx.getBean(BudgetPolicy.class);
                    assertThat(policy).isInstanceOfSatisfying(HierarchicalBudgetPolicy.class, h -> {
                        assertThat(h.limits().perRun()).isEqualTo(2.00);
                        assertThat(h.limits().perNode()).isEqualTo(Double.POSITIVE_INFINITY);
                        assertThat(h.limits().perCall()).isEqualTo(Double.POSITIVE_INFINITY);
                    });
                });
    }

    @Test
    void budgetPolicyRegisteredWhenOnlyPerNodeConfigured() {
        runner.withUserConfiguration(CostMeterConfig.class)
                .withPropertyValues("agentflow4j.budget.per-node=0.50")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(BudgetPolicy.class);
                    BudgetPolicy policy = ctx.getBean(BudgetPolicy.class);
                    assertThat(policy).isInstanceOfSatisfying(HierarchicalBudgetPolicy.class, h -> {
                        assertThat(h.limits().perRun()).isEqualTo(Double.POSITIVE_INFINITY);
                        assertThat(h.limits().perNode()).isEqualTo(0.50);
                        assertThat(h.limits().perCall()).isEqualTo(Double.POSITIVE_INFINITY);
                    });
                });
    }

    @Test
    void budgetPolicyRegisteredWhenOnlyPerCallConfigured() {
        runner.withUserConfiguration(CostMeterConfig.class)
                .withBean(CostEstimator.class, CostEstimator::perCall)
                .withPropertyValues("agentflow4j.budget.per-call=0.05")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(BudgetPolicy.class);
                    BudgetPolicy policy = ctx.getBean(BudgetPolicy.class);
                    assertThat(policy).isInstanceOfSatisfying(HierarchicalBudgetPolicy.class, h -> {
                        assertThat(h.limits().perRun()).isEqualTo(Double.POSITIVE_INFINITY);
                        assertThat(h.limits().perNode()).isEqualTo(Double.POSITIVE_INFINITY);
                        assertThat(h.limits().perCall()).isEqualTo(0.05);
                    });
                });
    }

    @Test
    void budgetPolicyIsPrototypeScopedReturningFreshInstancesPerLookup() {
        runner.withUserConfiguration(CostMeterConfig.class)
                .withPropertyValues("agentflow4j.budget.per-run=2.00")
                .run(ctx -> {
                    ObjectProvider<BudgetPolicy> provider = ctx.getBeanProvider(BudgetPolicy.class);
                    BudgetPolicy first = provider.getObject();
                    BudgetPolicy second = provider.getObject();

                    assertThat(first).isNotSameAs(second);

                    first.record("node", AgentResult.ofText("ok"));
                    assertThat(first.spent(BudgetPolicy.Scope.RUN, "node")).isEqualTo(1.0);
                    assertThat(second.spent(BudgetPolicy.Scope.RUN, "node")).isZero();
                });
    }

    @Test
    void budgetPolicyBindsAllLimitsAndDisabledWhenStarterDisabled() {
        runner.withUserConfiguration(CostMeterConfig.class)
                .withBean(CostEstimator.class, CostEstimator::perCall)
                .withPropertyValues(
                        "agentflow4j.budget.per-run=2.00",
                        "agentflow4j.budget.per-node=0.50",
                        "agentflow4j.budget.per-call=0.05")
                .run(ctx -> {
                    AgentFlow4jBudgetProperties props = ctx.getBean(AgentFlow4jBudgetProperties.class);
                    assertThat(props.hasAnyLimit()).isTrue();
                    BudgetPolicy policy = ctx.getBean(BudgetPolicy.class);
                    assertThat(policy).isInstanceOfSatisfying(HierarchicalBudgetPolicy.class, h -> {
                        assertThat(h.limits().perRun()).isEqualTo(2.00);
                        assertThat(h.limits().perNode()).isEqualTo(0.50);
                        assertThat(h.limits().perCall()).isEqualTo(0.05);
                    });
                });

        runner.withPropertyValues(
                        "agentflow4j.enabled=false",
                        "agentflow4j.budget.per-run=2.00")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(BudgetPolicy.class));
    }

    @Test
    void userDefinedBudgetPolicyTakesPrecedenceWithoutCostMeter() {
        runner.withUserConfiguration(CustomBudgetPolicyConfig.class)
                .withPropertyValues("agentflow4j.budget.per-run=2.00")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(BudgetPolicy.class);
                    assertThat(ctx.getBean(BudgetPolicy.class)).isSameAs(BudgetPolicy.NOOP);
                });
    }

    @Test
    void budgetPolicyUsesCustomEstimatorAndMeterWhenPresent() {
        runner.withUserConfiguration(CustomCostFunctionsConfig.class)
                .withPropertyValues("agentflow4j.budget.per-call=0.50")
                .run(ctx -> {
                    BudgetPolicy policy = ctx.getBean(BudgetPolicy.class);
                    assertThat(policy.check("node", AgentContext.of("hi")).denied()).isTrue();
                    policy.record("node", AgentResult.ofText("ok"));
                    assertThat(policy.spent(BudgetPolicy.Scope.RUN, "node")).isEqualTo(0.25);
                });
    }

    @Test
    void budgetPropertiesHelpersCoverAllBranches() {
        AgentFlow4jBudgetProperties empty = new AgentFlow4jBudgetProperties(null, null, null);
        assertThat(empty.hasAnyLimit()).isFalse();
        assertThat(empty.toBudgetLimits().perRun()).isEqualTo(Double.POSITIVE_INFINITY);

        AgentFlow4jBudgetProperties runOnly = new AgentFlow4jBudgetProperties(1.0, null, null);
        assertThat(runOnly.hasAnyLimit()).isTrue();
        assertThat(runOnly.toBudgetLimits().perRun()).isEqualTo(1.0);
        assertThat(runOnly.toBudgetLimits().perNode()).isEqualTo(Double.POSITIVE_INFINITY);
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

    @Configuration
    static class CostMeterConfig {
        @Bean
        CostMeter costMeter() {
            return CostMeter.perCall();
        }
    }

    @Configuration
    static class CustomBudgetPolicyConfig {
        @Bean
        BudgetPolicy budgetPolicy() {
            return BudgetPolicy.NOOP;
        }
    }

    @Configuration
    static class CustomCostFunctionsConfig {
        @Bean
        CostEstimator costEstimator() {
            return (node, ctx) -> 1.0;
        }

        @Bean
        CostMeter costMeter() {
            return (node, result) -> 0.25;
        }
    }
}
