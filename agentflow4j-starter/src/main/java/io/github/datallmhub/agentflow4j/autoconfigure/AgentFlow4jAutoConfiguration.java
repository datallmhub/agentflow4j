package io.github.datallmhub.agentflow4j.autoconfigure;

import io.github.datallmhub.agentflow4j.graph.AgentListener;
import io.github.datallmhub.agentflow4j.graph.BudgetPolicy;
import io.github.datallmhub.agentflow4j.graph.CostEstimator;
import io.github.datallmhub.agentflow4j.graph.CostMeter;
import io.github.datallmhub.agentflow4j.squad.RoutingStrategy;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Scope;

@AutoConfiguration
@ConditionalOnProperty(prefix = "agentflow4j", name = "enabled", havingValue = "true",
        matchIfMissing = true)
@EnableConfigurationProperties({AgentFlow4jProperties.class, AgentFlow4jBudgetProperties.class})
public class AgentFlow4jAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    RoutingStrategy defaultRoutingStrategy(AgentFlow4jProperties properties,
                                           ObjectProvider<ChatClient> chatClientProvider) {
        AgentFlow4jProperties.Squad.DefaultRoutingStrategy choice =
                properties.getSquad().getDefaultRoutingStrategy();
        if (choice == AgentFlow4jProperties.Squad.DefaultRoutingStrategy.LLM_DRIVEN) {
            ChatClient client = chatClientProvider.getIfAvailable();
            if (client != null) {
                return RoutingStrategy.llmDriven(client);
            }
        }
        return RoutingStrategy.first();
    }

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    @ConditionalOnMissingBean
    @Conditional(OnAnyBudgetLimitCondition.class)
    BudgetPolicy budgetPolicy(AgentFlow4jBudgetProperties properties,
                              ObjectProvider<CostEstimator> costEstimatorProvider,
                              ObjectProvider<CostMeter> costMeterProvider) {
        CostMeter meter = costMeterProvider.getIfAvailable();
        if (meter == null) {
            throw new IllegalStateException(
                    "agentflow4j.budget.* is configured, which requires a CostMeter bean "
                            + "(for example CostMeter.perCall() or CostMeter.totalTokens().scaledBy(...)). "
                            + "Define a CostMeter bean or remove the agentflow4j.budget.* limit properties.");
        }
        CostEstimator estimator = costEstimatorProvider.getIfAvailable();
        if (estimator == null) {
            if (properties.perCall() != null) {
                throw new IllegalStateException(
                        "agentflow4j.budget.per-call is configured, which requires a CostEstimator bean: "
                                + "the limit is checked against the estimated cost before the call runs. "
                                + "Define a CostEstimator bean or remove agentflow4j.budget.per-call.");
            }
            estimator = CostEstimator.zero();
        }
        return BudgetPolicy.hierarchical(properties.toBudgetLimits(), estimator, meter);
    }

    // A prototype bean is only created on lookup: create one at startup so that an invalid
    // budget configuration fails there instead of in the first run.
    @Bean
    @Conditional(OnAnyBudgetLimitCondition.class)
    SmartInitializingSingleton budgetPolicyValidator(ObjectProvider<BudgetPolicy> budgetPolicyProvider) {
        return budgetPolicyProvider::getIfUnique;
    }

    @Bean
    @ConditionalOnClass(MeterRegistry.class)
    @ConditionalOnBean(MeterRegistry.class)
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "agentflow4j.observability", name = "metrics",
            havingValue = "true", matchIfMissing = true)
    AgentListener micrometerAgentListener(MeterRegistry registry) {
        return new MicrometerAgentListener(registry);
    }

    static final class OnAnyBudgetLimitCondition extends AnyNestedCondition {

        OnAnyBudgetLimitCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "agentflow4j.budget", name = "per-run")
        static class PerRunConfigured {
        }

        @ConditionalOnProperty(prefix = "agentflow4j.budget", name = "per-node")
        static class PerNodeConfigured {
        }

        @ConditionalOnProperty(prefix = "agentflow4j.budget", name = "per-call")
        static class PerCallConfigured {
        }
    }
}
