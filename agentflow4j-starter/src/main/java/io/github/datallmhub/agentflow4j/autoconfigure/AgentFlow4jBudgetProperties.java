package io.github.datallmhub.agentflow4j.autoconfigure;

import io.github.datallmhub.agentflow4j.graph.BudgetLimits;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration properties for auto-configuring a
 * {@link io.github.datallmhub.agentflow4j.graph.BudgetPolicy} bean under
 * {@code agentflow4j.budget}.
 *
 * @param perRun   total cost ceiling for one graph run ({@code null} leaves run spend unbounded)
 * @param perNode  cost ceiling for a single node across all attempts ({@code null} leaves node spend unbounded)
 * @param perCall  cost ceiling for a single attempt ({@code null} leaves call spend unbounded)
 * @param currency currency code associated with configured budget amounts (defaults to {@code "USD"})
 */
@ConfigurationProperties("agentflow4j.budget")
public record AgentFlow4jBudgetProperties(
        @Nullable Double perRun,
        @Nullable Double perNode,
        @Nullable Double perCall,
        @DefaultValue("USD") @Nullable String currency
) {

    public AgentFlow4jBudgetProperties {
        if (currency == null || currency.isBlank()) {
            currency = "USD";
        }
    }

    /** Returns {@code true} when at least one budget tier limit is configured. */
    public boolean hasAnyLimit() {
        return perRun != null || perNode != null || perCall != null;
    }

    /** Builds {@link BudgetLimits} with any unset tier left unbounded. */
    public BudgetLimits toBudgetLimits() {
        BudgetLimits.Builder builder = BudgetLimits.builder();
        if (perRun != null) {
            builder.perRun(perRun);
        }
        if (perNode != null) {
            builder.perNode(perNode);
        }
        if (perCall != null) {
            builder.perCall(perCall);
        }
        return builder.build();
    }
}
