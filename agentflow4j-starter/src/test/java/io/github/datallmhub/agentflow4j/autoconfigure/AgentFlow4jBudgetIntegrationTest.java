package io.github.datallmhub.agentflow4j.autoconfigure;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.graph.AgentGraph;
import io.github.datallmhub.agentflow4j.graph.BudgetPolicy;
import io.github.datallmhub.agentflow4j.graph.CostEstimator;
import io.github.datallmhub.agentflow4j.graph.CostMeter;
import io.github.datallmhub.agentflow4j.graph.HierarchicalBudgetPolicy;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Full Spring Boot integration tests verifying {@link BudgetPolicy} auto-configuration
 * against YAML properties in {@code application-budget.yml}.
 */
class AgentFlow4jBudgetIntegrationTest {

    @Nested
    @SpringBootTest(classes = MeteredConfig.class)
    @ActiveProfiles("budget")
    class WhenBudgetPropertiesConfiguredFromYaml {

        @Autowired
        AgentFlow4jBudgetProperties properties;

        @Autowired
        ObjectProvider<BudgetPolicy> budgetPolicyProvider;

        @Test
        void bindsPropertiesAndCreatesPrototypeBudgetPolicyBeans() {
            assertThat(properties.perRun()).isEqualTo(2.00);
            assertThat(properties.perNode()).isEqualTo(0.50);
            assertThat(properties.perCall()).isEqualTo(0.05);

            BudgetPolicy first = budgetPolicyProvider.getObject();
            BudgetPolicy second = budgetPolicyProvider.getObject();
            assertThat(first).isNotSameAs(second);
            assertThat(first).isInstanceOfSatisfying(HierarchicalBudgetPolicy.class, policy -> {
                assertThat(policy.limits().perRun()).isEqualTo(2.00);
                assertThat(policy.limits().perNode()).isEqualTo(0.50);
                assertThat(policy.limits().perCall()).isEqualTo(0.05);
            });
        }

        @Test
        void injectedBudgetPolicyEnforcesConfiguredLimitsAcrossIndependentGraphRuns() {
            // application-budget.yml sets per-call=0.05, per-node=0.50, per-run=2.00.
            // MeteredConfig charges 0.04 per call: 2 nodes = 0.08 total per run (within limits).
            AgentGraph firstRun = AgentGraph.builder()
                    .name("budget-yaml-run-1")
                    .addNode("a", c -> AgentResult.ofText("a"))
                    .addNode("b", c -> AgentResult.ofText("b"))
                    .addEdge("a", "b")
                    .budgetPolicy(budgetPolicyProvider.getObject())
                    .build();

            AgentResult firstResult = firstRun.invoke(AgentContext.of("run-1"));
            assertThat(firstResult.isInterrupted()).isFalse();
            assertThat(firstResult.text()).isEqualTo("b");

            // A second run gets a fresh prototype instance so prior spend does not carry over.
            AgentGraph secondRun = AgentGraph.builder()
                    .name("budget-yaml-run-2")
                    .addNode("a", c -> AgentResult.ofText("a"))
                    .addNode("b", c -> AgentResult.ofText("b"))
                    .addEdge("a", "b")
                    .budgetPolicy(budgetPolicyProvider.getObject())
                    .build();

            AgentResult secondResult = secondRun.invoke(AgentContext.of("run-2"));
            assertThat(secondResult.isInterrupted()).isFalse();
            assertThat(secondResult.text()).isEqualTo("b");
        }
    }

    @Nested
    @SpringBootTest(classes = EstimatorAndMeterConfig.class)
    @ActiveProfiles("budget")
    class WhenBudgetExceededUsingInjectedBean {

        @Autowired
        ObjectProvider<BudgetPolicy> budgetPolicyProvider;

        @Test
        void injectedBudgetPolicyInterruptsGraphWhenYamlLimitExceeded() {
            AgentGraph graph = AgentGraph.builder()
                    .name("budget-yaml-exceeded")
                    .addNode("step", c -> AgentResult.ofText("ok"))
                    .budgetPolicy(budgetPolicyProvider.getObject())
                    .build();

            AgentResult result = graph.invoke(AgentContext.of("test"));

            assertThat(result.isInterrupted()).isTrue();
            assertThat(result.interrupt().reason()).isEqualTo("budget.exceeded:CALL");
        }
    }

    @Nested
    @SpringBootTest(classes = BaseConfig.class)
    class WhenBudgetPropertiesAbsent {

        @Autowired
        ObjectProvider<BudgetPolicy> budgetPolicyProvider;

        @Test
        void budgetPolicyBeanIsNotCreated() {
            assertThat(budgetPolicyProvider.getIfAvailable()).isNull();
        }
    }

    @Nested
    @SpringBootTest(classes = UserOverrideConfig.class)
    @ActiveProfiles("budget")
    class WhenUserDefinesBudgetPolicyBean {

        @Autowired
        BudgetPolicy budgetPolicy;

        @Test
        void userDefinedBeanOverridesAutoConfiguredBean() {
            assertThat(budgetPolicy).isSameAs(BudgetPolicy.NOOP);
        }
    }

    @Configuration
    @ImportAutoConfiguration(AgentFlow4jAutoConfiguration.class)
    static class BaseConfig {
    }

    @Configuration
    @ImportAutoConfiguration(AgentFlow4jAutoConfiguration.class)
    static class MeteredConfig {

        @Bean
        CostEstimator costEstimator() {
            return (node, ctx) -> 0.04;
        }

        @Bean
        CostMeter costMeter() {
            return (node, result) -> 0.04;
        }
    }

    @Configuration
    @ImportAutoConfiguration(AgentFlow4jAutoConfiguration.class)
    static class EstimatorAndMeterConfig {

        @Bean
        CostEstimator costEstimator() {
            return (node, ctx) -> 0.10;
        }

        @Bean
        CostMeter costMeter() {
            return CostMeter.perCall();
        }
    }

    @Configuration
    @ImportAutoConfiguration(AgentFlow4jAutoConfiguration.class)
    static class UserOverrideConfig {

        @Bean
        BudgetPolicy budgetPolicy() {
            return BudgetPolicy.NOOP;
        }
    }
}
