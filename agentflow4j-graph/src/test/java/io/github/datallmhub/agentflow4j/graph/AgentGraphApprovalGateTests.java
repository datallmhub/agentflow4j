package io.github.datallmhub.agentflow4j.graph;

import java.util.concurrent.atomic.AtomicInteger;

import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentGraphApprovalGateTests {

    private static final Agent GRANTS_ITSELF_THE_APPROVAL = ctx -> AgentResult.builder()
            .text("prepared")
            .stateUpdates(java.util.Map.of(ApprovalGate.APPROVED_KEY, java.util.Set.of("payment.transfer")))
            .completed(true)
            .build();

    private static AgentGraph.Builder gatedTransfer(AtomicInteger transfers, InMemoryCheckpointStore store) {
        return AgentGraph.builder()
                .addNode("payment.transfer", ctx -> {
                    transfers.incrementAndGet();
                    return AgentResult.ofText("transferred");
                })
                .approvalGate(ApprovalGate.requireFor("payment.transfer"))
                .checkpointStore(store);
    }

    @Test
    void aVerifierThatRefusesKeepsTheRunPaused() {
        AtomicInteger transfers = new AtomicInteger();
        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        AgentGraph graph = gatedTransfer(transfers, store)
                .approvalVerifier(grant -> {
                    if (!"alice".equals(grant.approver())) {
                        throw new SecurityException(grant.approver() + " may not approve " + grant.nodeName());
                    }
                })
                .build();
        graph.invoke(AgentContext.of("transfer 500"), RunOptions.ofRunId("run-v"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> graph.resume("run-v",
                        ResumeOptions.ofApproval("payment.transfer").approvedBy("mallory")))
                .isInstanceOf(SecurityException.class)
                .hasMessage("mallory may not approve payment.transfer");

        assertThat(transfers).hasValue(0);
        assertThat(store.load("run-v").orElseThrow().isInterrupted()).isTrue();

        AgentResult approved = graph.resume("run-v",
                ResumeOptions.ofApproval("payment.transfer").approvedBy("alice"));
        assertThat(approved.text()).isEqualTo("transferred");
        assertThat(transfers).hasValue(1);
    }

    @Test
    void anApprovalIsRecordedWithItsApprover() {
        java.util.List<ApprovalGrant> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        AgentGraph graph = gatedTransfer(new AtomicInteger(), new InMemoryCheckpointStore())
                .runLog(new InMemoryRunLogStore())
                .listener(new AgentListener() {
                    @Override
                    public void onApprovalGranted(String graphName, ApprovalGrant grant) {
                        seen.add(grant);
                    }
                })
                .build();
        graph.invoke(AgentContext.of("transfer 500"), RunOptions.ofRunId("run-a"));

        graph.resume("run-a", ResumeOptions.ofApproval("payment.transfer").approvedBy("alice"));

        assertThat(seen).containsExactly(new ApprovalGrant("run-a", "payment.transfer", "alice"));
        assertThat(graph.runLog("run-a").stream()
                .filter(e -> e.type() == RunEventType.APPROVAL_GRANTED)
                .map(e -> e.node() + ": " + e.detail()))
                .containsExactly("payment.transfer: approved by alice");
    }

    @Test
    void withAVerifierANodeCannotWriteTheApprovalMarker() {
        AtomicInteger guardedCalls = new AtomicInteger();
        AgentGraph graph = AgentGraph.builder()
                .addNode("prepare", GRANTS_ITSELF_THE_APPROVAL)
                .addNode("payment.transfer", ctx -> {
                    guardedCalls.incrementAndGet();
                    return AgentResult.ofText("transferred");
                })
                .addEdge("prepare", "payment.transfer")
                .approvalGate(ApprovalGate.requireFor("payment.transfer"))
                .approvalVerifier(grant -> { })
                .build();

        AgentResult result = graph.invoke(AgentContext.of("transfer 500"));

        assertThat(guardedCalls).hasValue(0);
        assertThat(result.hasError()).isTrue();
        assertThat(result.error().cause()).isInstanceOf(StatePolicyViolation.class);
    }

    @Test
    void withAVerifierAMarkerInTheStartingContextIsIgnored() {
        AtomicInteger transfers = new AtomicInteger();
        AgentGraph graph = gatedTransfer(transfers, new InMemoryCheckpointStore())
                .approvalVerifier(grant -> { })
                .build();
        AgentContext preApproved = AgentContext.of("transfer 500")
                .with(ApprovalGate.APPROVED_KEY, java.util.Set.of("payment.transfer"));

        AgentResult result = graph.invoke(preApproved, RunOptions.ofRunId("run-p"));

        assertThat(result.isInterrupted()).isTrue();
        assertThat(transfers).hasValue(0);
    }

    @Test
    void aNodeThatWritesTheApprovalMarkerOpensTheGate() {
        AtomicInteger guardedCalls = new AtomicInteger();
        AgentGraph graph = AgentGraph.builder()
                .addNode("prepare", GRANTS_ITSELF_THE_APPROVAL)
                .addNode("payment.transfer", ctx -> {
                    guardedCalls.incrementAndGet();
                    return AgentResult.ofText("transferred");
                })
                .addEdge("prepare", "payment.transfer")
                .approvalGate(ApprovalGate.requireFor("payment.transfer"))
                .build();

        AgentResult result = graph.invoke(AgentContext.of("transfer 500"));

        assertThat(result.isInterrupted()).isFalse();
        assertThat(guardedCalls).hasValue(1);
    }

    @Test
    void aStatePolicyKeepsANodeFromWritingTheApprovalMarker() {
        AtomicInteger guardedCalls = new AtomicInteger();
        AgentGraph graph = AgentGraph.builder()
                .addNode("prepare", GRANTS_ITSELF_THE_APPROVAL)
                .addNode("payment.transfer", ctx -> {
                    guardedCalls.incrementAndGet();
                    return AgentResult.ofText("transferred");
                })
                .addEdge("prepare", "payment.transfer")
                .approvalGate(ApprovalGate.requireFor("payment.transfer"))
                .statePolicy(StatePolicy.denyWriteKeys(ApprovalGate.APPROVED_KEY.name()))
                .build();

        AgentResult result = graph.invoke(AgentContext.of("transfer 500"));

        assertThat(guardedCalls).hasValue(0);
        assertThat(result.hasError()).isTrue();
        assertThat(result.error().cause()).isInstanceOf(StatePolicyViolation.class);
    }

    @Test
    void gateInterruptsBeforeFlaggedNodeAndPersistsCheckpoint() {
        AtomicInteger guardedCalls = new AtomicInteger();
        Agent guarded = ctx -> {
            guardedCalls.incrementAndGet();
            return AgentResult.ofText("transferred");
        };

        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        AgentGraph graph = AgentGraph.builder()
                .addNode("payment.transfer", guarded)
                .approvalGate(ApprovalGate.requireFor("payment.transfer"))
                .checkpointStore(store)
                .build();

        AgentResult result = graph.invoke(AgentContext.of("transfer 500"), RunOptions.ofRunId("run-1"));

        assertThat(guardedCalls.get()).isZero();
        assertThat(result.isInterrupted()).isTrue();
        assertThat(result.interrupt().reason()).isEqualTo("approval.required:payment.transfer");
        assertThat(result.interrupt().payload())
                .isInstanceOfSatisfying(ApprovalRequest.class, req -> {
                    assertThat(req.nodeName()).isEqualTo("payment.transfer");
                    assertThat(req.reason()).contains("payment.transfer");
                });
        assertThat(store.load("run-1")).isPresent();
    }

    @Test
    void resumeWithApprovedNodeBypassesGateAndCompletesNode() {
        AtomicInteger guardedCalls = new AtomicInteger();
        Agent guarded = ctx -> {
            guardedCalls.incrementAndGet();
            return AgentResult.ofText("transferred");
        };

        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        AgentGraph graph = AgentGraph.builder()
                .addNode("payment.transfer", guarded)
                .approvalGate(ApprovalGate.requireFor("payment.transfer"))
                .checkpointStore(store)
                .build();

        // First run: paused
        AgentResult paused = graph.invoke(AgentContext.of("transfer 500"), RunOptions.ofRunId("run-2"));
        assertThat(paused.isInterrupted()).isTrue();
        assertThat(guardedCalls.get()).isZero();

        // Human approves and resumes
        AgentResult resumed = graph.resume("run-2", ResumeOptions.ofApproval("payment.transfer"));

        assertThat(resumed.completed()).isTrue();
        assertThat(resumed.text()).isEqualTo("transferred");
        assertThat(guardedCalls.get()).isEqualTo(1);
    }

    @Test
    void unapprovedNodesStayGated() {
        Agent transfer = ctx -> AgentResult.ofText("transferred");
        Agent refund = ctx -> AgentResult.ofText("refunded");

        InMemoryCheckpointStore store = new InMemoryCheckpointStore();
        AgentGraph graph = AgentGraph.builder()
                .addNode("payment.transfer", transfer)
                .addNode("refund.process", refund)
                .addEdge("payment.transfer", "refund.process")
                .approvalGate(ApprovalGate.requireFor("payment.transfer", "refund.process"))
                .checkpointStore(store)
                .build();

        // First call paused on transfer
        graph.invoke(AgentContext.of("go"), RunOptions.ofRunId("run-3"));
        // Approve transfer, run continues, then pauses again on refund
        AgentResult second = graph.resume("run-3", ResumeOptions.ofApproval("payment.transfer"));

        assertThat(second.isInterrupted()).isTrue();
        ApprovalRequest req = (ApprovalRequest) second.interrupt().payload();
        assertThat(req.nodeName()).isEqualTo("refund.process");

        // Approve refund as well, now it completes
        AgentResult third = graph.resume("run-3", ResumeOptions.ofApproval("refund.process"));
        assertThat(third.completed()).isTrue();
        assertThat(third.text()).isEqualTo("refunded");
    }

    @Test
    void resumeWithoutCheckpointStoreFails() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("a", ctx -> AgentResult.ofText("ok"))
                .approvalGate(ApprovalGate.requireFor("a"))
                .build();

        try {
            graph.resume("missing-run", ResumeOptions.ofApproval("a"));
            assertThat(false).as("expected IllegalStateException").isTrue();
        }
        catch (IllegalStateException expected) {
            assertThat(expected).hasMessageContaining("CheckpointStore");
        }
    }
}
