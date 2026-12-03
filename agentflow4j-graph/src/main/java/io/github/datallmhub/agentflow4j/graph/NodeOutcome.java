package io.github.datallmhub.agentflow4j.graph;

import io.github.datallmhub.agentflow4j.core.AgentResult;

/** What the attempts of one node ended with, and how long they took in all. */
record NodeOutcome(AgentResult result, long durationNanos) {
}
