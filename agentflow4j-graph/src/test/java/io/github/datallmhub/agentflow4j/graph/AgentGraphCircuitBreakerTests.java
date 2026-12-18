package io.github.datallmhub.agentflow4j.graph;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import io.github.datallmhub.agentflow4j.core.Agent;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentEvent;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import static org.assertj.core.api.Assertions.assertThat;

class AgentGraphCircuitBreakerTests {

    /** Simple counting breaker: opens after {@code openAfter} calls; while open, throws. */
    private static final class TestBreaker implements CircuitBreakerPolicy {
        private final int openAfter;
        private int calls;
        private boolean open;
        int executions;
        int shortCircuits;

        TestBreaker(int openAfter) {
            this.openAfter = openAfter;
            this.open = openAfter == 0;
        }

        @Override
        public <T> T execute(String nodeName, Supplier<T> call) {
            if (open) {
                shortCircuits++;
                throw new IllegalStateException("breaker open for " + nodeName);
            }
            executions++;
            try {
                return call.get();
            } finally {
                if (++calls >= openAfter) {
                    open = true;
                }
            }
        }
    }

    @Test
    void nodeExecutesThroughBreakerOnHappyPath() {
        TestBreaker breaker = new TestBreaker(Integer.MAX_VALUE);
        Agent ok = ctx -> AgentResult.ofText("ok");

        AgentGraph graph = AgentGraph.builder()
                .addNode("n", ok, null, breaker)
                .build();

        AgentResult r = graph.invoke(AgentContext.of("go"));
        assertThat(r.completed()).isTrue();
        assertThat(breaker.executions).isEqualTo(1);
        assertThat(breaker.shortCircuits).isZero();
    }

    @Test
    void retryAttemptsIterateThroughBreakerAndHaltWhenItOpens() {
        TestBreaker breaker = new TestBreaker(2);
        AtomicInteger calls = new AtomicInteger();
        Agent failing = ctx -> {
            calls.incrementAndGet();
            throw new RuntimeException("transient");
        };

        RetryPolicy retry = new RetryPolicy(5, Duration.ZERO, Duration.ZERO, 1.0, 0.0,
                FailureClassifier.defaults().orElse(FailureClassifier.alwaysTransient()));
        AgentGraph graph = AgentGraph.builder()
                .addNode("flaky", failing, retry, breaker)
                .build();

        AgentResult r = graph.invoke(AgentContext.of("go"));

        assertThat(r.hasError()).isTrue();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(breaker.executions).isEqualTo(2);
        assertThat(breaker.shortCircuits).isEqualTo(3);
    }

    @Test
    void breakerOpenErrorFlowsThroughSkipNodePolicy() {
        TestBreaker breaker = new TestBreaker(0);
        Agent next = ctx -> AgentResult.ofText("recovered");

        AgentGraph graph = AgentGraph.builder()
                .addNode("blocked", ctx -> AgentResult.ofText("never runs"), null, breaker)
                .addNode("after", next)
                .addEdge("blocked", "after")
                .errorPolicy(ErrorPolicy.SKIP_NODE)
                .build();

        AgentResult r = graph.invoke(AgentContext.of("go"));

        assertThat(r.text()).isEqualTo("recovered");
        assertThat(breaker.shortCircuits).isEqualTo(1);
    }

    @Test
    void openBreakerDoesNotCallAgentOnStream() {
        TestBreaker breaker = new TestBreaker(0);
        AtomicInteger calls = new AtomicInteger();
        Agent blocked = ctx -> {
            calls.incrementAndGet();
            return AgentResult.ofText("never");
        };

        AgentGraph graph = AgentGraph.builder()
                .addNode("n", blocked, null, breaker)
                .build();

        AgentResult r = finalResult(graph.invokeStream(AgentContext.of("go")));

        assertThat(r.hasError()).isTrue();
        assertThat(r.error().cause())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("breaker open");
        assertThat(calls.get()).isZero();
        assertThat(breaker.shortCircuits).isEqualTo(1);
    }

    @Test
    void streamRetriesAskTheBreakerOncePerAttempt() {
        TestBreaker breaker = new TestBreaker(2);
        AtomicInteger calls = new AtomicInteger();
        Agent failing = ctx -> {
            calls.incrementAndGet();
            throw new RuntimeException("transient");
        };

        RetryPolicy retry = new RetryPolicy(5, Duration.ZERO, Duration.ZERO, 1.0, 0.0,
                FailureClassifier.defaults().orElse(FailureClassifier.alwaysTransient()));
        AgentGraph graph = AgentGraph.builder()
                .addNode("flaky", failing, retry, breaker)
                .build();

        AgentResult r = finalResult(graph.invokeStream(AgentContext.of("go")));

        assertThat(r.hasError()).isTrue();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(breaker.executions).isEqualTo(2);
        assertThat(breaker.shortCircuits).isEqualTo(3);
    }

    @Test
    void streamedEventsReachSubscriberBeforeNodeCompletes() {
        TestBreaker breaker = new TestBreaker(Integer.MAX_VALUE);
        Sinks.Empty<Void> firstTokenSeen = Sinks.empty();
        Agent emitting = new Agent() {
            @Override
            public AgentResult execute(AgentContext ctx) {
                return AgentResult.ofText("done");
            }

            @Override
            public Flux<AgentEvent> executeStream(AgentContext ctx) {
                // The producer cannot finish until the subscriber has seen the first token.
                return Flux.<AgentEvent>just(AgentEvent.token("hel"))
                        .concatWith(firstTokenSeen.asMono()
                                .timeout(Duration.ofSeconds(5))
                                .thenReturn(AgentEvent.token("lo"))
                                .onErrorReturn(TimeoutException.class,
                                        AgentEvent.token("timed out waiting for the first token")))
                        .concatWithValues(AgentEvent.completed(AgentResult.ofText("done")));
            }
        };

        AgentGraph graph = AgentGraph.builder()
                .addNode("n", emitting, null, breaker)
                .build();

        List<String> tokens = new CopyOnWriteArrayList<>();
        AgentResult r = finalResult(graph.invokeStream(AgentContext.of("go")).doOnNext(event -> {
            if (event instanceof AgentEvent.Token token) {
                tokens.add(token.chunk());
                if (token.chunk().equals("hel")) {
                    firstTokenSeen.tryEmitEmpty();
                }
            }
        }).timeout(Duration.ofSeconds(15)));

        assertThat(r.completed()).isTrue();
        assertThat(r.text()).isEqualTo("done");
        assertThat(tokens).containsExactly("hel", "lo");
        assertThat(breaker.executions).isEqualTo(1);
    }

    private static AgentResult finalResult(Flux<AgentEvent> stream) {
        AgentEvent last = stream.blockLast();
        assertThat(last).isInstanceOf(AgentEvent.Completed.class);
        return ((AgentEvent.Completed) last).result();
    }
}
