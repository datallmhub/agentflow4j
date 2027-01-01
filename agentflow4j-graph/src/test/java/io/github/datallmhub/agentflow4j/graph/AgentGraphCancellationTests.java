package io.github.datallmhub.agentflow4j.graph;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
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
import io.github.datallmhub.agentflow4j.core.AgentEvent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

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
    void aStreamedBranchStillRunningAtTheDeadlineIsCancelled() throws Exception {
        CountDownLatch slowInterrupted = new CountDownLatch(1);
        Agent slowStreaming = new Agent() {
            @Override
            public AgentResult execute(AgentContext context) {
                return AgentResult.ofText("late");
            }

            @Override
            public Flux<AgentEvent> executeStream(AgentContext context) {
                // Emits a token, then never completes.
                return Flux.concat(Flux.just(AgentEvent.token("s1")), Flux.<AgentEvent>never())
                        .doOnCancel(slowInterrupted::countDown);
            }
        };
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("fast", ctx -> AgentResult.ofText("fast"))
                .addNode("slow", slowStreaming)
                .addEdge("fork", "fast")
                .addEdge("fork", "slow")
                .build();

        long start = System.nanoTime();
        List<AgentEvent> events = graph.invokeStream(AgentContext.of("go"),
                RunOptions.ofTimeout(Duration.ofMillis(300))).collectList().block(Duration.ofSeconds(10));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(elapsedMs).isLessThan(5_000);
        assertThat(events).contains(new AgentEvent.Scoped("slow", AgentEvent.token("s1")));
        assertThat(events.get(events.size() - 1)).isInstanceOfSatisfying(AgentEvent.Completed.class, c -> {
            assertThat(c.result().error().nodeName()).isEqualTo("slow");
            assertThat(c.result().error().cause())
                    .isInstanceOf(TimeoutException.class)
                    .hasMessageContaining("while running node 'slow'");
        });
        assertThat(slowInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void disposingAStreamedRunCancelsTheBranchesOfItsWave() throws Exception {
        CountDownLatch bothEntered = new CountDownLatch(2);
        CountDownLatch bothInterrupted = new CountDownLatch(2);
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("slow", blockingUntilInterrupted(bothEntered, bothInterrupted))
                .addNode("slower", blockingUntilInterrupted(bothEntered, bothInterrupted))
                .addEdge("fork", "slow")
                .addEdge("fork", "slower")
                .build();

        Disposable run = graph.invokeStream(AgentContext.of("go")).subscribe();
        assertThat(bothEntered.await(5, TimeUnit.SECONDS)).isTrue();
        run.dispose();

        assertThat(bothInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void cancellingFromOnNextCancelsTheBranchesOfTheWave() throws Exception {
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch slowInterrupted = new CountDownLatch(1);
        Agent talking = new Agent() {
            @Override
            public AgentResult execute(AgentContext context) {
                return AgentResult.ofText("hi");
            }

            @Override
            public Flux<AgentEvent> executeStream(AgentContext context) {
                return Flux.defer(() -> {
                    try {
                        // Speaks once the other branch is running.
                        slowEntered.await(5, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return Flux.just(AgentEvent.token("hi"), AgentEvent.completed(AgentResult.ofText("hi")));
                });
            }
        };
        AgentGraph graph = AgentGraph.builder()
                .addNode("fork", ctx -> AgentResult.ofText("fork"))
                .addNode("talking", talking)
                .addNode("slow", blockingUntilInterrupted(slowEntered, slowInterrupted))
                .addEdge("fork", "talking")
                .addEdge("fork", "slow")
                .build();

        // takeUntil cancels from inside onNext, on the thread that emitted the event.
        AgentEvent last = graph.invokeStream(AgentContext.of("go"))
                .takeUntil(e -> e instanceof AgentEvent.Scoped)
                .blockLast(Duration.ofSeconds(10));

        assertThat(last).isEqualTo(new AgentEvent.Scoped("talking", AgentEvent.token("hi")));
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
