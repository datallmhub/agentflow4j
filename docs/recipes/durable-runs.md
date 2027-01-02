# Durable runs: crash mid-workflow, resume where you left off

The most common question about agent runtimes: *"what happens if a step fails in the middle?"*

AF4J checkpoints after **every step**: one node in a sequential run, or the group of branches that run in parallel. If a step fails, the process crashes, or you deliberately pause for a human, you `resume(runId)` and execution continues **from the step that didn't finish**: the steps that already succeeded do not re-run (and their LLM calls aren't paid for again).

Two limits follow from this. Branches that were running in parallel when the process died all run again, including a branch that had already finished. And a node stopped halfway through its own side effect runs again from the start, so a node with a side effect should be idempotent (see G-06 in [Validation](../validation.md)).

## The store

State is persisted through a `CheckpointStore`. Two production backends ship in `agentflow4j-checkpoint` (JDBC and Redis); `InMemoryCheckpointStore` lives in the graph module for tests.

Typed state (`StateKey<T>`) is serialized with a Jackson codec. Register the keys you put in state so they survive the round-trip:

```java
StateKey<String> ROUTE = StateKey.of("route", String.class);

JacksonCheckpointCodec codec =
        new JacksonCheckpointCodec(new StateTypeRegistry().register(ROUTE));

JdbcCheckpointStore store =
        new JdbcCheckpointStore(jdbcTemplate, new DataSourceTransactionManager(dataSource), codec);
store.createTableIfMissing();
```

(For Redis: `new RedisCheckpointStore(redisOperations, codec)`, same `CheckpointStore` interface, nothing else changes.)

## Run with a runId

```java
AgentGraph graph = AgentGraph.builder()
        .addNode("plan", planAgent)
        .addNode("approve", approveAgent)     // interrupts for human sign-off
        .addNode("dispatch", dispatchAgent)
        .addEdge("plan", "approve")
        .addEdge("approve", "dispatch")
        .checkpointStore(store)
        .build();

AgentResult result = graph.invoke(AgentContext.of("ticket-42"), RunOptions.ofRunId("run-42"));
```

`plan` runs and writes `ROUTE=team-A` to state. `approve` returns `AgentResult.interrupted("need human approval")`. The graph persists a checkpoint whose `nextNode` is `approve`, with the state captured, and returns: `dispatch` never fires.

```java
result.isInterrupted();                          // true
store.load("run-42").orElseThrow().nextNode();   // "approve"
store.load("run-42").orElseThrow().context().get(ROUTE);  // "team-A": it survived serialization
```

## Resume, even after a full restart

The checkpoint is the only thing that needs to survive. You can rebuild the graph from scratch (new process, new agent instances) and resume off the store:

```java
// fresh JVM, brand-new AgentGraph + agents, same CheckpointStore
AgentResult done = graph.resume("run-42", ResumeOptions.ofMessages(new UserMessage("approved by alice")));

done.text();   // "dispatched to team-A"
```

What happens:
- `plan` does **not** re-run: it already completed before the checkpoint
- `approve` re-enters (it's the node that interrupted), now sees the human's message and proceeds
- `dispatch` runs with the state restored from the checkpoint (`ROUTE=team-A`)
- on success, the checkpoint is **deleted** automatically

## One caller at a time

*Available from 1.2.0.*

By default nothing stops two callers from resuming the same run: a double click on an approval link runs the node twice, and a run that died in the middle of a node is rerun from that node. Turn on `exclusiveResume` to get the opposite:

```java
AgentGraph graph = AgentGraph.builder()
        // nodes, edges, approvalGate ...
        .checkpointStore(store)
        .exclusiveResume(true)
        .build();
```

- **One resume wins.** `resume(runId, ...)` first claims the run in the store. A second call for the same run fails with `RunInDoubtException` or `CheckpointConflictException` before any node runs.
- **A run that stopped mid-node waits for you.** After a crash or a failed node, the graph cannot know whether the side effect of that node happened. `resume(runId)` fails with `RunInDoubtException`, which names the nodes concerned. Once you have checked, `resume(runId, ResumeOptions.none().takingOver())` runs them again.
- **A node that did complete is not run twice.** If the refund was issued, say so and give its result: the run goes on from the next node. See [below](#settle-a-node-that-did-complete).
- **A run id is in use once at a time.** `invoke` with a run id that already has a checkpoint fails: resume that run, or delete its checkpoint first.
- **A caller that lost the run stops.** If a run is taken over while its first owner is still alive, the next checkpoint of that owner is refused and its run ends with a `CheckpointConflictException` instead of advancing a second time.

The claim is atomic on the three built-in stores. The JDBC store needs a `revision` column: `createTableIfMissing()` creates it, and on a table created before 1.2 you add it once:

```sql
ALTER TABLE agent_checkpoint ADD COLUMN revision BIGINT DEFAULT 0 NOT NULL;
```

A store of your own gets the same guarantee by overriding `saveIfUnchanged`; without it the check and the save are two steps, and two callers arriving at the same instant can still both get through. `exclusiveResume` is marked `@Experimental`: its API may change in a minor release.

### Settle a node that did complete

`takingOver()` repeats the side effect. When you have checked that it happened, pass the result instead:

```java
try {
    graph.resume(runId);
}
catch (RunInDoubtException inDoubt) {
    // inDoubt.nodes() is [refund], and the payment provider confirms refund R-42
    graph.resume(runId, ResumeOptions.none().settling("refund", AgentResult.builder()
            .text("refunded")
            .stateUpdates(Map.of(REFUND_ID, "R-42"))
            .build()));
}
```

`refund` does not run again. Its result is treated like one the node returned: the `StatePolicy` checks its state writes, listeners and the run log see the node complete (with a duration of 0), and the next checkpoint holds it. The approval gate is not asked again.

When parallel branches are in doubt, settle each of them, or add `takingOver()` to run the others again. Settling a run that is paused, a node that was not running, or a run of a graph without `exclusiveResume(true)` fails with an `IllegalStateException`, and nothing is claimed or run.

## The three failure modes, handled

| Failure | Behaviour |
|---|---|
| **Transient** (network blip, rate limit) | `RetryPolicy` retries with backoff: `RetryPolicy.exponential(3, Duration.ofMillis(200))`, per-node override, predicate for which exceptions are worth retrying |
| **Crash mid-run** (JVM dies at step 3 of 5) | `resume(runId)` picks up at step 3; steps 1–2 don't re-run |
| **Permanent** (bad input, logic error) | `ErrorPolicy` decides: `FAIL_FAST` stops with the error surfaced, `SKIP_NODE` logs and continues |

Combine them: a flaky step retries, a crashed run resumes, an unrecoverable step stops cleanly, and the [run log](../run-log.md) shows exactly which node failed and why.

## See also

- [Resilience & error handling](../resilience.md): RetryPolicy, ErrorPolicy, circuit breaker
- [Approval gate](../approval-gate.md): the human-in-the-loop variant of "interrupt then resume"
- [Run log](../run-log.md): the timeline that makes a failed run debuggable
