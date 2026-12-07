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
    @SpringBootTest(classes = BaseConfig.class)
    @ActiveProfiles("budget")
    class WhenBudgetPropertiesConfiguredFromYaml {

        @Autowired
        AgentFlow4jBudgetProperties properties;

        @Autowired
        BudgetPolicy budgetPolicy;

        @Test
        void bindsPropertiesAndCreatesBudgetPolicyBean() {
            assertThat(properties.perRun()).isEqualTo(2.00);
            assertThat(properties.perNode()).isEqualTo(0.50);
            assertThat(properties.perCall()).isEqualTo(0.05);
            assertThat(properties.currency()).isEqualTo("USD");

            assertThat(budgetPolicy).isInstanceOfSatisfying(HierarchicalBudgetPolicy.class, policy -> {
                assertThat(policy.limits().perRun()).isEqualTo(2.00);
                assertThat(policy.limits().perNode()).isEqualTo(0.50);
                assertThat(policy.limits().perCall()).isEqualTo(0.05);
            });
        }

        @Test
        void wiredBudgetPolicyEnforcesConfiguredLimitsOnAgentGraph() {
            BudgetPolicy boundedPolicy = BudgetPolicy.hierarchical(
                    properties.toBudgetLimits(),
                    (node, ctx) -> 0.10,
                    CostMeter.perCall());

            AgentGraph graph = AgentGraph.builder()
                    .name("budget-yaml-test")
                    .addNode("step", c -> AgentResult.ofText("ok"))
                    .budgetPolicy(boundedPolicy)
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

    @Nested
    @SpringBootTest(classes = CustomCostCollaboratorsConfig.class)
    @ActiveProfiles("budget")
    class WhenUserDefinesCostCollaborators {

        @Autowired
        BudgetPolicy budgetPolicy;

        @Test
        void autoConfiguredPolicyUsesUserEstimatorAndMeter() {
            assertThat(budgetPolicy.check("node", AgentContext.of("go")).denied()).isTrue();
        }
    }

    @Configuration
    @ImportAutoConfiguration(AgentFlow4jAutoConfiguration.class)
    static class BaseConfig {
    }

    @Configuration
    @ImportAutoConfiguration(AgentFlow4jAutoConfiguration.class)
    static class UserOverrideConfig {

        @Bean
        BudgetPolicy budgetPolicy() {
            return BudgetPolicy.NOOP;
        }
    }

    @Configuration
    @ImportAutoConfiguration(AgentFlow4jAutoConfiguration.class)
    static class CustomCostCollaboratorsConfig {

        @Bean
        CostEstimator costEstimator() {
            return (node, ctx) -> 0.10;
        }

        @Bean
        CostMeter costMeter() {
            return CostMeter.perCall();
        }
    }
}
