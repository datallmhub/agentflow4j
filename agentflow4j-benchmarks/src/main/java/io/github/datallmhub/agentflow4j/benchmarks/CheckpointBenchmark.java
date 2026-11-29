package io.github.datallmhub.agentflow4j.benchmarks;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.github.datallmhub.agentflow4j.checkpoint.JacksonCheckpointCodec;
import io.github.datallmhub.agentflow4j.checkpoint.JdbcCheckpointStore;
import io.github.datallmhub.agentflow4j.checkpoint.StateTypeRegistry;
import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.StateKey;
import io.github.datallmhub.agentflow4j.graph.Checkpoint;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * What a checkpoint costs for a conversation of forty messages: encoding,
 * decoding, and a save and a load on in-memory H2. A real database adds its
 * network round trip to the last two.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class CheckpointBenchmark {

    private static final StateKey<String> PLAN = StateKey.of("plan", String.class);

    private JacksonCheckpointCodec codec;
    private Checkpoint checkpoint;
    private String payload;
    private JdbcCheckpointStore store;

    @Setup
    public void prepare() {
        codec = new JacksonCheckpointCodec(new StateTypeRegistry().register(PLAN));
        List<Message> conversation = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            conversation.add(new UserMessage("Question " + i + ": " + "why does the refund of order 42 fail? ".repeat(4)));
            conversation.add(new AssistantMessage("Answer " + i + ": " + "the payment provider rejects it. ".repeat(8)));
        }
        AgentContext context = AgentContext.empty().withMessages(conversation).with(PLAN, "refund, then notify");
        checkpoint = new Checkpoint("run-bench", "notify", context, 7, null);
        payload = codec.encode(checkpoint);

        SingleConnectionDataSource ds = new SingleConnectionDataSource(
                "jdbc:h2:mem:bench;DB_CLOSE_DELAY=-1", "sa", "", true);
        store = new JdbcCheckpointStore(new JdbcTemplate(ds), new DataSourceTransactionManager(ds), codec);
        store.createTableIfMissing();
        store.save(checkpoint);
    }

    @Benchmark
    public String encode() {
        return codec.encode(checkpoint);
    }

    @Benchmark
    public Checkpoint decode() {
        return codec.decode(payload);
    }

    @Benchmark
    public void saveOnH2() {
        store.save(checkpoint);
    }

    @Benchmark
    public Checkpoint loadFromH2() {
        return store.load("run-bench").orElseThrow();
    }
}
