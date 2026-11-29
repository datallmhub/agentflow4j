package io.github.datallmhub.agentflow4j.squad;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.core.AgentUsage;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


class ParallelAgentTests {

    @Test
    void runsBranchesAndConcatenatesTexts() {
        ParallelAgent parallel = ParallelAgent.builder()
                .branch("a", ctx -> AgentResult.ofText("ALPHA"))
                .branch("b", ctx -> AgentResult.ofText("BETA"))
                .build();

        AgentResult result = parallel.execute(AgentContext.of("go"));
        assertThat(result.text()).isEqualTo("ALPHA\n\nBETA");
        assertThat(result.completed()).isTrue();
    }

    @Test
    void branchesReallyRunInParallel() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();

        Agent slow = ctx -> {
            int n = inFlight.incrementAndGet();
            peak.accumulateAndGet(n, Math::max);
            try { Thread.sleep(40); } catch (InterruptedException ignored) {}
            inFlight.decrementAndGet();
            return AgentResult.ofText("x");
        };

        ParallelAgent parallel = ParallelAgent.builder()
                .branch("a", slow)
                .branch("b", slow)
                .branch("c", slow)
                .build();

        parallel.execute(AgentContext.of("go"));
        assertThat(peak.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void failedBranchSurfacesAsErrorResultInCombiner() {
        ParallelAgent.Combiner capturing = (ctx, results) -> {
            assertThat(results.get("bad").hasError()).isTrue();
            return AgentResult.ofText("combined");
        };

        ParallelAgent parallel = ParallelAgent.builder()
                .branch("ok", ctx -> AgentResult.ofText("ok"))
                .branch("bad", ctx -> { throw new RuntimeException("boom"); })
                .combiner(capturing)
                .build();

        AgentResult r = parallel.execute(AgentContext.of("go"));
        assertThat(r.text()).isEqualTo("combined");
    }

    @Test
    void defaultCombinerReportsAFailedBranchInsteadOfAPartialAnswer() {
        ParallelAgent parallel = ParallelAgent.builder()
                .branch("ok", ctx -> AgentResult.builder().text("ok").usage(AgentUsage.of(10, 5)).build())
                .branch("bad", ctx -> { throw new IllegalStateException("boom"); })
                .build();

        AgentResult r = parallel.execute(AgentContext.of("go"));

        assertThat(r.hasError()).isTrue();
        assertThat(r.completed()).isFalse();
        assertThat(r.error().nodeName()).isEqualTo("bad");
        assertThat(r.error().cause()).hasMessage("boom");
        assertThat(r.usage()).isEqualTo(new AgentUsage(10, 5, 15));
    }

    @Test
    void defaultCombinerPassesOnABranchInterrupt() {
        ParallelAgent parallel = ParallelAgent.builder()
                .branch("ok", ctx -> AgentResult.ofText("ok"))
                .branch("waiting", ctx -> AgentResult.interrupted("needs.human"))
                .build();

        AgentResult r = parallel.execute(AgentContext.of("go"));

        assertThat(r.isInterrupted()).isTrue();
        assertThat(r.completed()).isFalse();
        assertThat(r.interrupt().reason()).isEqualTo("needs.human");
    }

    @Test
    void combinerSumsUsageAcrossBranches() {
        ParallelAgent parallel = ParallelAgent.builder()
                .branch("a", ctx -> AgentResult.builder()
                        .text("x").usage(AgentUsage.of(10, 5)).build())
                .branch("b", ctx -> AgentResult.builder()
                        .text("y").usage(AgentUsage.of(3, 2)).build())
                .build();

        AgentResult r = parallel.execute(AgentContext.of("go"));
        assertThat(r.usage()).isEqualTo(new AgentUsage(13, 7, 20));
    }

    @Test
    void timeoutReturnsFailedResultWhenBranchTooSlow() {
        ParallelAgent parallel = ParallelAgent.builder()
                .branch("slow", ctx -> {
                    try { Thread.sleep(5000); } catch (InterruptedException ignored) {}
                    return AgentResult.ofText("never");
                })
                .timeout(Duration.ofMillis(100))
                .build();

        AgentResult r = parallel.execute(AgentContext.of("go"));
        assertThat(r.hasError()).isTrue();
    }

    @Test
    void builderRejectsEmptyBranches() {
        assertThatThrownBy(() -> ParallelAgent.builder().build())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void builderRejectsDuplicateBranch() {
        assertThatThrownBy(() -> ParallelAgent.builder()
                .branch("a", ctx -> AgentResult.ofText("1"))
                .branch("a", ctx -> AgentResult.ofText("2"))
                .build())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void maxConcurrencyOneSerializesBranches() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();

        Agent slow = ctx -> {
            int n = inFlight.incrementAndGet();
            peak.accumulateAndGet(n, Math::max);
            try { Thread.sleep(20); } catch (InterruptedException ignored) {}
            inFlight.decrementAndGet();
            return AgentResult.ofText("x");
        };

        ParallelAgent parallel = ParallelAgent.builder()
                .branch("a", slow)
                .branch("b", slow)
                .branch("c", slow)
                .maxConcurrency(1)
                .build();

        parallel.execute(AgentContext.of("go"));
        assertThat(peak.get()).isEqualTo(1);
    }

    @Test
    void builderRejectsNonPositiveMaxConcurrency() {
        assertThatThrownBy(() -> ParallelAgent.builder().maxConcurrency(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ParallelAgent.builder().maxConcurrency(-3))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
