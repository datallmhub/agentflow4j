package io.github.datallmhub.agentflow4j.graph;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a run does with the branches of a wave when it times out or its caller is interrupted. */
class AgentGraphCancellationTests {

    @Test
    void aBranchStillRunningAtTheDeadlineIsCancelled() throws Exception {
        CountDownLatch slowInterrupted = new CountDownLatch(1);
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("fast", ctx -> AgentResult.ofText("fast"))
                .addNode("slow", blockingUntilInterrupted(new CountDownLatch(1), slowInterrupted))
                .addEdge("fork", "fast")
                .addEdge("fork", "slow")
                .build();

        long start = System.nanoTime();
        AgentResult result = graph.invoke(AgentContext.of("go"), RunOptions.ofTimeout(Duration.ofMillis(300)));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(elapsedMs).isLessThan(5_000);
        assertThat(result.hasError()).isTrue();
        assertThat(result.error().nodeName()).isEqualTo("slow");
        assertThat(result.error().cause())
                .isInstanceOf(TimeoutException.class)
                .hasMessageContaining("while running node 'slow'");
        assertThat(slowInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aCancelledBranchDoesNotStartAnotherAttempt() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        Agent flaky = ctx -> {
            attempts.incrementAndGet();
            throw new UncheckedIOException(new IOException("connection reset"));
        };
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("flaky", flaky, RetryPolicy.exponential(5, Duration.ofMillis(400)))
                .addNode("other", ctx -> AgentResult.ofText("other"))
                .addEdge("fork", "flaky")
                .addEdge("fork", "other")
                .build();

        AgentResult result = graph.invoke(AgentContext.of("go"), RunOptions.ofTimeout(Duration.ofMillis(150)));

        assertThat(result.hasError()).isTrue();
        // Left alone, the branch would have retried four more times in the background.
        Thread.sleep(1_500);
        assertThat(attempts).hasValue(1);
    }

    @Test
    void anInterruptedCallerStopsTheWaveOnce() throws Exception {
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch slowInterrupted = new CountDownLatch(1);
        AtomicBoolean callerStillInterrupted = new AtomicBoolean();
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("slow", blockingUntilInterrupted(slowEntered, slowInterrupted))
                .addNode("slower", blockingUntilInterrupted(new CountDownLatch(1), new CountDownLatch(1)))
                .addEdge("fork", "slow")
                .addEdge("fork", "slower")
                .build();

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<AgentResult> run = caller.submit(() -> {
                AgentResult r = graph.invoke(AgentContext.of("go"));
                callerStillInterrupted.set(Thread.currentThread().isInterrupted());
                return r;
            });
            assertThat(slowEntered.await(5, TimeUnit.SECONDS)).isTrue();
            caller.shutdownNow();

            AgentResult result = run.get(5, TimeUnit.SECONDS);
            assertThat(result.hasError()).isTrue();
            assertThat(result.error().cause()).isInstanceOf(InterruptedException.class);
        }
        finally {
            caller.shutdownNow();
        }
        assertThat(callerStillInterrupted).isTrue();
        assertThat(slowInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void anErrorTheJvmCannotRecoverFromIsNotTurnedIntoANodeFailure() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("broken", ctx -> {
                    throw new StackOverflowError("simulated");
                })
                .build();

        assertThatThrownBy(() -> graph.invoke(AgentContext.of("go"))).isInstanceOf(StackOverflowError.class);
    }

    @Test
    void anOrdinaryErrorStillFailsTheNode() {
        AgentGraph graph = AgentGraph.builder()
                .addNode("broken", ctx -> {
                    throw new AssertionError("a check inside the node failed");
                })
                .build();

        AgentResult result = graph.invoke(AgentContext.of("go"));

        assertThat(result.hasError()).isTrue();
        assertThat(result.error().cause()).isInstanceOf(AssertionError.class);
    }

    private static Agent blockingUntilInterrupted(CountDownLatch entered, CountDownLatch interrupted) {
        return ctx -> {
            entered.countDown();
            try {
                Thread.sleep(30_000);
            }
            catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return AgentResult.ofText("late");
        };
    }
}
