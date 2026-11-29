package io.github.datallmhub.agentflow4j.checkpoint;

import io.github.datallmhub.agentflow4j.core.AgentContext;
import io.github.datallmhub.agentflow4j.core.AgentResult;
import io.github.datallmhub.agentflow4j.graph.AgentGraph;
import io.github.datallmhub.agentflow4j.graph.ApprovalGate;
import io.github.datallmhub.agentflow4j.graph.ResumeOptions;
import io.github.datallmhub.agentflow4j.graph.RunInDoubtException;
import io.github.datallmhub.agentflow4j.graph.RunOptions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * One step of {@link ProcessRestartTests}, run in a JVM of its own so that the
 * test can let it exit, or kill it, between two steps. Everything it knows
 * comes from the database.
 */
public final class RestartProbe {

    static final String RUN = "run-restart";
    static final String TABLE = "restart_checkpoint";
    static final String EFFECTS = "restart_effects";

    private RestartProbe() {
    }

    public static void main(String[] args) throws Exception {
        String step = args[0];
        DriverManagerDataSource ds = new DriverManagerDataSource(args[1], args[2], args[3]);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        JdbcCheckpointStore store = new JdbcCheckpointStore(jdbc, new DataSourceTransactionManager(ds),
                new JacksonCheckpointCodec(new StateTypeRegistry()), TABLE);
        boolean hangs = step.equals("start-and-hang");
        AgentGraph graph = AgentGraph.builder()
                .addNode("plan", ctx -> AgentResult.ofText("planned"))
                .addNode("charge", ctx -> {
                    // The side effect lands first, as a payment would before its confirmation comes back.
                    jdbc.update("INSERT INTO " + EFFECTS + " (run_id) VALUES (?)", RUN);
                    if (hangs) {
                        System.out.println("CHARGING");
                        System.out.flush();
                        sleepForever();
                    }
                    return AgentResult.ofText("charged");
                })
                .addEdge("plan", "charge")
                .approvalGate(step.startsWith("gated") ? ApprovalGate.requireFor("charge") : ApprovalGate.NONE)
                .checkpointStore(store)
                .exclusiveResume(true)
                .build();

        switch (step) {
            case "gated-start", "start-and-hang" -> report(graph.invoke(AgentContext.of("pay"), RunOptions.ofRunId(RUN)));
            case "gated-approve" -> report(graph.resume(RUN, ResumeOptions.ofApproval("charge").approvedBy("alice")));
            case "resume" -> {
                try {
                    report(graph.resume(RUN));
                }
                catch (RunInDoubtException inDoubt) {
                    System.out.println("IN_DOUBT " + inDoubt.nodes());
                }
            }
            case "take-over" -> report(graph.resume(RUN, ResumeOptions.none().takingOver()));
            default -> throw new IllegalArgumentException(step);
        }
    }

    private static void report(AgentResult result) {
        System.out.println(result.isInterrupted() ? "PAUSED " + result.interrupt().reason()
                : result.hasError() ? "FAILED " + result.error().cause() : "DONE " + result.text());
    }

    private static void sleepForever() {
        try {
            Thread.sleep(Long.MAX_VALUE);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
