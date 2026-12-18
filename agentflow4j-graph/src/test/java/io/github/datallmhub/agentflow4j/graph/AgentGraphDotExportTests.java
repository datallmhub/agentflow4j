package io.github.datallmhub.agentflow4j.graph;

import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentGraphDotExportTests {

    private static final Agent NOOP = ctx -> AgentResult.ofText("ok");

    @Test
    void linearGraphProducesValidDot() {
        AgentGraph graph = AgentGraph.builder()
                .name("research-pipeline")
                .addNode("research", NOOP)
                .addNode("analyze", NOOP)
                .addNode("write", NOOP)
                .addEdge("research", "analyze")
                .addEdge("analyze", "write")
                .build();

        String dot = graph.toDot();

        assertThat(dot).startsWith("digraph \"research-pipeline\"");
        assertThat(dot).contains("rankdir=LR");
        assertThat(dot).contains("\"research\" [label=\"research\", style=bold]");
        assertThat(dot).contains("\"analyze\" [label=\"analyze\"]");
        assertThat(dot).contains("\"write\" [label=\"write\"]");
        assertThat(dot).contains("\"research\" -> \"analyze\"");
        assertThat(dot).contains("\"analyze\" -> \"write\"");
    }

    @Test
    void conditionalEdgeIsRenderedDashed() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("a", NOOP)
                .addNode("b", NOOP)
                .addEdge(Edge.conditional("a", ctx -> true, "b"))
                .build();

        String dot = graph.toDot();

        assertThat(dot).contains("\"a\" -> \"b\" [style=dashed, label=\"conditional\"]");
    }

    @Test
    void onResultEdgeIsRenderedDotted() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("check", NOOP)
                .addNode("finish", NOOP)
                .addEdge(Edge.onResult("check", (ctx, r) -> true, "finish"))
                .build();

        String dot = graph.toDot();

        assertThat(dot).contains("\"check\" -> \"finish\" [style=dotted, label=\"onResult\"]");
    }

    @Test
    void directEdgeHasNoStyleAnnotation() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("x", NOOP)
                .addNode("y", NOOP)
                .addEdge("x", "y")
                .build();

        String dot = graph.toDot();

        assertThat(dot).contains("\"x\" -> \"y\";");
        assertThat(dot).doesNotContain("\"x\" -> \"y\" [");
    }

    @Test
    void entryNodeHasBoldStyle() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("start", NOOP)
                .addNode("end", NOOP)
                .addEdge("start", "end")
                .build();

        String dot = graph.toDot();

        assertThat(dot).contains("\"start\" [label=\"start\", style=bold]");
        assertThat(dot).doesNotContain("\"end\" [label=\"end\", style=bold]");
    }

    @Test
    void approvalGateAppearsAsGraphLabel() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("a", NOOP)
                .approvalGate(ApprovalGate.requireFor("a"))
                .build();

        String dot = graph.toDot();

        assertThat(dot).contains("label=\"ApprovalGate\"");
    }

    @Test
    void noLabelWhenPoliciesAreDefault() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("a", NOOP)
                .build();

        String dot = graph.toDot();

        // The graph-level label should not appear for defaults
        assertThat(dot).doesNotContain("label=\"ApprovalGate\"");
        assertThat(dot).doesNotContain("label=\"ErrorPolicy");
    }

    @Test
    void rejectionRouteAppearsAsRedEdge() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("gated", NOOP)
                .addNode("fallback", NOOP)
                .approvalGate(ApprovalGate.requireFor("gated"))
                .onRejection("gated", "fallback")
                .build();

        String dot = graph.toDot();

        assertThat(dot).contains("\"gated\" -> \"fallback\" [style=dashed, color=red, label=\"rejection\"]");
        assertThat(dot).contains("fillcolor=orange");
    }

    @Test
    void mixedEdgeTypesAllRendered() {
        AgentGraph graph = AgentGraph.builder()
                .name("support-graph")
                .addNode("classify", NOOP)
                .addNode("specialist", NOOP)
                .addNode("reply", NOOP)
                .addEdge("classify", "specialist")
                .addEdge(Edge.conditional("specialist", ctx -> true, "reply"))
                .addEdge(Edge.onResult("classify", (ctx, r) -> false, "reply"))
                .build();

        String dot = graph.toDot();

        assertThat(dot).startsWith("digraph \"support-graph\"");
        // Direct edge
        assertThat(dot).contains("\"classify\" -> \"specialist\";");
        // Conditional edge
        assertThat(dot).contains("\"specialist\" -> \"reply\" [style=dashed");
        // OnResult edge
        assertThat(dot).contains("\"classify\" -> \"reply\" [style=dotted");
    }

    @Test
    void singleNodeGraphProducesValidDot() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("only", NOOP)
                .build();

        String dot = graph.toDot();

        assertThat(dot).contains("\"only\" [label=\"only\", style=bold]");
        assertThat(dot).endsWith("}\n");
    }
}
