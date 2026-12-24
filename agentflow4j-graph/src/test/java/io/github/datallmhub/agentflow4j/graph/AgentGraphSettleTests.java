package io.github.datallmhub.agentflow4j.graph;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentError;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.StateKey;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ResumeOptions#settling}: a node in doubt that did complete is given
 * its result instead of running again.
 */
class AgentGraphSettleTests {

    private static final StateKey<String> REFUND_ID = StateKey.of("refund.id", String.class);

    private static final AgentResult REFUNDED = AgentResult.builder()
            .text("refunded").stateUpdates(Map.of(REFUND_ID, "R-42")).build();

    private final InMemoryCheckpointStore store = new InMemoryCheckpointStore();
    private final AtomicInteger refunds = new AtomicInteger();

    /** refund (lost after the request was sent) then notify, which reads the refund id. */
    private AgentGraph.Builder refundGraph() {
        return AgentGraph.builder()
                .addNode("refund", ctx -> {
                    refunds.incrementAndGet();
                    throw new IllegalStateException("connection lost after the request was sent");
                })
                .addNode("notify", ctx -> AgentResult.ofText("notified " + ctx.get(REFUND_ID)))
                .addEdge("refund", "notify")
                .checkpointStore(store)
                .exclusiveResume(true);
    }

    @Test
    void theRunContinuesFromTheNextNodeWithTheSettledResult() {
        InMemoryRunLogStore runLog = new InMemoryRunLogStore();
        List<String> exits = new ArrayList<>();
        AgentGraph graph = refundGraph()
                .approvalGate(ApprovalGate.requireFor("refund"))
                .runLog(runLog)
                .listener(new AgentListener() {
                    @Override
                    public void onNodeExit(String graphName, String nodeName, AgentResult result, long durationNanos) {
                        exits.add(nodeName + "=" + result.text());
                    }
                })
                .build();
        graph.invoke(AgentContext.of("refund me"), RunOptions.ofRunId("run"));
        graph.resume("run", ResumeOptions.ofApproval("refund"));
        exits.clear();
        int logged = graph.runLog("run").size();

        AgentResult result = graph.resume("run", ResumeOptions.none().settling("refund", REFUNDED));

        assertThat(result.text()).isEqualTo("notified R-42");
        assertThat(refunds).hasValue(1);
        assertThat(exits).containsExactly("refund=refunded", "notify=notified R-42");
        List<AgentRunEvent> events = graph.runLog("run");
        assertThat(events.subList(logged, events.size())).extracting(AgentRunEvent::type).containsExactly(
                RunEventType.NODE_ENTER, RunEventType.NODE_EXIT, RunEventType.TRANSITION,
                RunEventType.NODE_ENTER, RunEventType.NODE_EXIT, RunEventType.GRAPH_COMPLETE);
        assertThat(store.load("run")).isEmpty();
    }

    @Test
    void theSettledResultIsInTheNextCheckpoint() {
        AgentGraph graph = refundGraph().approvalGate(ApprovalGate.requireFor("notify")).build();
        graph.invoke(AgentContext.of("refund me"), RunOptions.ofRunId("run"));

        AgentResult paused = graph.resume("run", ResumeOptions.none().settling("refund", REFUNDED));

        assertThat(paused.isInterrupted()).isTrue();
        Checkpoint checkpoint = store.load("run").orElseThrow();
        assertThat(checkpoint.nextNodes()).containsExactly("notify");
        assertThat(checkpoint.completedNodes()).containsExactly("refund");
        assertThat(checkpoint.context().get(REFUND_ID)).isEqualTo("R-42");
    }

    @Test
    void theStatePolicyChecksTheSettledResult() {
        AgentGraph graph = refundGraph().statePolicy(StatePolicy.denyWriteKeys("refund.id")).build();
        graph.invoke(AgentContext.of("refund me"), RunOptions.ofRunId("run"));

        AgentResult denied = graph.resume("run", ResumeOptions.none().settling("refund", REFUNDED));

        assertThat(denied.error().cause()).isInstanceOf(StatePolicyViolation.class);
        assertThatThrownBy(() -> graph.resume("run")).isInstanceOf(RunInDoubtException.class);
    }

    @Test
    void everyParallelBranchInDoubtNeedsADecision() {
        AtomicInteger emails = new AtomicInteger();
        AgentGraph graph = refundGraph()
                .addNode("start", ctx -> AgentResult.ofText("start"))
                .addNode("email", ctx -> AgentResult.ofText("email " + emails.incrementAndGet()))
                .entryNode("start")
                .addEdge("start", "refund")
                .addEdge("start", "email")
                .addEdge("email", "notify")
                .build();
        graph.invoke(AgentContext.of("refund me"), RunOptions.ofRunId("run"));
        ResumeOptions refundSettled = ResumeOptions.none().settling("refund", REFUNDED);

        assertThatThrownBy(() -> graph.resume("run", refundSettled))
                .isInstanceOfSatisfying(RunInDoubtException.class,
                        inDoubt -> assertThat(inDoubt.nodes()).containsExactly("email"));

        assertThat(graph.resume("run", refundSettled.takingOver()).text()).isEqualTo("notified R-42");
        assertThat(refunds).hasValue(1);
        assertThat(emails).hasValue(2);
    }

    @Test
    void aNodeThatIsNotInDoubtCannotBeSettled() {
        AgentGraph graph = refundGraph().approvalGate(ApprovalGate.requireFor("refund")).build();
        ResumeOptions settled = ResumeOptions.none().settling("refund", REFUNDED);
        graph.invoke(AgentContext.of("refund me"), RunOptions.ofRunId("run"));
        Checkpoint paused = store.load("run").orElseThrow();

        assertThatIllegalStateException().isThrownBy(() -> graph.resume("run", settled))
                .withMessageContaining("not in doubt").withMessageContaining("paused before [refund]");
        assertThat(store.load("run").orElseThrow().revision()).isEqualTo(paused.revision());

        graph.resume("run", ResumeOptions.ofApproval("refund"));
        assertThatIllegalStateException()
                .isThrownBy(() -> graph.resume("run", ResumeOptions.none().settling("notify", REFUNDED)))
                .withMessageContaining("'notify'").withMessageContaining("stopped at [refund]");
        assertThat(refunds).hasValue(1);
    }

    @Test
    void settlingNeedsExclusiveResume() {
        AgentGraph graph = refundGraph().exclusiveResume(false).build();
        graph.invoke(AgentContext.of("refund me"), RunOptions.ofRunId("run"));

        assertThatIllegalStateException()
                .isThrownBy(() -> graph.resume("run", ResumeOptions.none().settling("refund", REFUNDED)))
                .withMessageContaining("exclusiveResume(true)");
    }

    @Test
    void onlyACompletedResultSettlesANode() {
        ResumeOptions options = ResumeOptions.none();
        assertThatIllegalArgumentException().isThrownBy(() -> options.settling("refund",
                AgentResult.failed(AgentError.of("refund", new IllegalStateException("no")))));
        assertThatIllegalArgumentException().isThrownBy(() -> options.settling("refund",
                AgentResult.interrupted("later")));
    }

    @Test
    void theOtherOptionsKeepWhatWasSettled() {
        ResumeOptions options = ResumeOptions.none().settling("refund", REFUNDED).takingOver().approvedBy("alice")
                .withApproval("a").withToolApproval("t").withRejection("r", "no").withInvalidated("i").withMessages();
        assertThat(options.settledNodes()).containsOnlyKeys("refund");
        assertThat(options.takeOver()).isTrue();
    }
}
