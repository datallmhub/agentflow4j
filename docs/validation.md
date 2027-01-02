---
description: "What AF4J guarantees and how far each guarantee is proven: the test behind every governance claim, and what that test does not prove."
---

# Validation

What AF4J guarantees, and how far each guarantee is proven. Every entry names the test that checks it and says what that test does not prove. No claim without its limit.

This page describes `main`, which is ahead of the last release. G-11, G-12 and G-13 are available from 1.2.0, and so are `ApprovalVerifier`, `rejectUngovernedTools` and `ToolCallRedactor`, which G-01, G-02 and G-04 mention.

## Evidence levels

| Level | What it means |
|---|---|
| **Checked by test** | An automated test in this repository asserts the behaviour. It runs on every push and pull request, on JDK 17 and 21, and again against Spring AI 1.0 and 1.1. |
| **Checked against a stand-in** | Tested, but against an in-memory or mocked dependency instead of the real one. |
| **Documented, not tested** | Implemented and documented, with no dedicated test asserting it yet. |

The test names below link to the source. `graph`, `squad` and `checkpoint` are the modules they live in.

[graph-tests]: https://github.com/datallmhub/agentflow4j/tree/main/agentflow4j-graph/src/test/java/io/github/datallmhub/agentflow4j/graph
[squad-tests]: https://github.com/datallmhub/agentflow4j/tree/main/agentflow4j-squad/src/test/java/io/github/datallmhub/agentflow4j/squad
[checkpoint-tests]: https://github.com/datallmhub/agentflow4j/tree/main/agentflow4j-checkpoint/src/test/java/io/github/datallmhub/agentflow4j/checkpoint

## Guarantees

### G-01. A denied tool call never reaches the tool

**Checked by test.** [`PolicyToolCallbackTests`][squad-tests]`.deniesCallAndDoesNotInvokeDelegateWhenPolicyRefuses`, and for MCP tools [`McpToolCompatibilityTests`][squad-tests]`.mcpToolsGoThroughToolPolicyAndAudit`, which verifies that the MCP server never receives the denied call.

**Limit.** The policy covers tools registered on the `ExecutorAgent`. Tools registered directly on the `ChatClient` bypass it: the agent logs their names once, and refuses to run when it was built with `rejectUngovernedTools(true)` ([`ToolResolutionFallbackTests`][squad-tests]`.toolsDeclaredOnTheChatClientAreRefusedWhenTheAgentAsksForIt`). A rule matches on the name the tool is exposed under, and that name can change with the Spring AI line: see [MCP tools](mcp.md).

On Spring AI 1.0 and 1.1, a tool the agent never offered can still run ([CVE-2026-59318](https://spring.io/security/cve-2026-59318)). When the model names a tool that is not in the request, Spring AI looks it up in its global resolver. In a Spring Boot application that resolver knows the `ToolCallback` beans and the function beans of the whole application, and on 1.0 the tools of every `ToolCallbackProvider` bean too, MCP clients included. The agent never wrapped that tool, so the call skips the policy and the record of G-02. Spring AI 2.1, the line AF4J is built on since 1.1.0, refuses such a call by default. On 1.0 and 1.1, declare a resolver that knows nothing:

```java
@Bean
ToolCallbackResolver toolCallbackResolver() {
    return toolName -> null;
}
```

The run then fails instead of running the tool: [`ToolResolutionFallbackTests`][squad-tests]`.aToolTheAgentDoesNotOfferFailsTheRunWhenTheResolverKnowsNothing`. The price is that tools referenced by name with `toolNames(...)` no longer resolve.

### G-02. Every tool call is recorded, allowed or denied

**Checked by test.** [`RecordingToolCallbackTests`][squad-tests]`.successCallIsRecordedWithParsedArgsAndResult` and `.failureCallIsRecordedWithErrorAndRethrows`. The denied MCP call in G-01 is asserted to be on the record as a failed call.

**Limit.** The record is returned on the node's `AgentResult` and sent to listeners. Keeping it beyond the run is the application's job. The arguments and the result are recorded as they are unless the agent has a `ToolCallRedactor`, which masks or cuts them before they leave it (`.aRedactorMasksWhatIsRecordedButNotWhatTheToolReceives`). Nothing is masked by default. A tool that Spring AI resolves outside the agent's list is not recorded: see the limit of G-01.

### G-03. A budget stops the run before the next node

**Checked by test.** [`AgentGraphBudgetTests`][graph-tests]`.runBudgetStopsGraphAcrossNodes`, `.nodeBudgetStopsSecondAttemptOfSameNode` and `.callBudgetFailsFastBeforeNodeIsEverInvoked`. Branches running in parallel share the budget instead of each seeing all of it: `.parallelBranchesShareTheRunBudget` and [`HierarchicalBudgetPolicyTests`][graph-tests]`.concurrentReservationsNeverExceedTheRunBudget`.

**Limit.** The budget is checked before a node runs, not while the model is answering. A call that turns out more expensive than estimated is recorded after the fact, and it is the next call that is refused. Sharing between parallel branches holds for the built-in `HierarchicalBudgetPolicy`: a custom `BudgetPolicy` has to implement `reserve` and `release` to get it. A cost meter based on tokens depends on the provider reporting usage, which not every provider does while streaming.

### G-04. A gated node does not run until it is approved

**Checked by test.** [`AgentGraphApprovalGateTests`][graph-tests]`.gateInterruptsBeforeFlaggedNodeAndPersistsCheckpoint`, `.unapprovedNodesStayGated` and `.resumeWithApprovedNodeBypassesGateAndCompletesNode`. The streaming path is covered by [`AgentGraphStreamGovernanceTests`][graph-tests]`.approvalGateInterruptsStreamBeforeFlaggedNode`.

An approval can be checked and attributed: an `ApprovalVerifier` refuses it before anything is marked (`.aVerifierThatRefusesKeepsTheRunPaused`), and the approver named with `approvedBy` is on the run log (`.anApprovalIsRecordedWithItsApprover`).

**Limit.** AF4J does not authenticate the approver: the name passed to `approvedBy` is recorded as given, and establishing it belongs to the application, for example with Spring Security. Without an `ApprovalVerifier`, any caller of `resume` can approve. Resuming needs a `CheckpointStore`. The approval is a marker in the graph state, under the key `__approval.granted`: a node that writes it, or a caller that starts the run with it, opens the gate (`.aNodeThatWritesTheApprovalMarkerOpensTheGate`). A `StatePolicy` that denies writes to that key closes the first path (`.aStatePolicyKeepsANodeFromWritingTheApprovalMarker`), and a graph built with an `ApprovalVerifier` closes both (`.withAVerifierANodeCannotWriteTheApprovalMarker`, `.withAVerifierAMarkerInTheStartingContextIsIgnored`).

### G-05. An approval pauses only the branch it gates

**Checked by test.** [`AgentGraphParallelTests`][graph-tests]`.approvalPausesOnlyTheGatedBranch` and `.aJoinWaitsForABranchHeldBackByApproval`.

**Limit.** In streaming mode branches are visited one after another, so nothing runs concurrently there.

### G-06. A rerun does not repeat a node that already ran

**Checked by test.** [`AgentGraphRejectionTests`][graph-tests]`.rejectionReroutesWithoutReplayingSideEffects` and `.invalidatingANodeMakesItRunAgain`. A skipped node still takes the transition its result chose when it ran: `.aSkippedNodeTakesTheResultBasedTransitionItTookWhenItRan`. A node in doubt that is settled with its result does not run again: [`AgentGraphSettleTests`][graph-tests]`.theRunContinuesFromTheNextNodeWithTheSettledResult`.

**Limit.** The protection is per node. A node that crashes halfway through its own side effect is not covered: making one node idempotent is still the node's job. By default such a run is rerun from that node; with `exclusiveResume` it waits for a decision instead, see G-11. If its side effect did happen, `ResumeOptions.settling` continues after it without running it again.

### G-07. Two branches cannot silently overwrite each other

**Checked by test.** [`AgentGraphParallelTests`][graph-tests]`.conflictingWritesFailTheRun`, `.identicalWritesFromTwoBranchesAreNotAConflict` and `.stateOfBothBranchesIsMergedAndTheJoinRunsOnce`.

**Limit.** The conflict is detected when the branches join, so both branches have already run and spent their tokens by then.

### G-08. A denied state write is not applied

**Checked by test.** [`AgentGraphStatePolicyTests`][graph-tests]`.deniedWriteSurfacesAsAgentErrorUnderFailFast` and `.firstDeniedKeyShortCircuitsTheRest`.

**Limit.** The policy is write-only by design: reading a key is never intercepted. It also cannot see what a node does outside the graph state.

### G-09. A budget or permanent failure is not retried

**Checked by test.** [`AgentGraphReasonAwareRetryTests`][graph-tests]`.budgetExceededExceptionInterruptsRunInsteadOfRetrying`, `.permanentFailureIsNotRetriedUnderDefaultClassifier` and `.transientIoFailureIsRetriedUnderDefaultClassifier`.

**Limit.** Spring's HTTP exceptions are recognised by class name. A failure no classifier recognises is treated as permanent, so it is not retried unless you say so.

### G-10. A paused run survives a restart

**Checked by test.** [`ProcessRestartTests`][checkpoint-tests]`.aRunPausedByOneProcessIsResumedByAnother` pauses a run in one JVM and resumes it in another, on PostgreSQL. `.aRunWhoseProcessIsKilledMidNodeIsInDoubtAndRunsAgainOnlyWhenTakenOver` kills the JVM in the middle of a node. The stores themselves run against PostgreSQL 16, MySQL 8.4 and Redis 7 in [`PostgresCheckpointStoreTests`][checkpoint-tests], `MySqlCheckpointStoreTests` and `RedisCheckpointStoreContainerTests`.

**Limit.** These tests start the databases with Docker and are skipped where it is not available: they run in CI, not necessarily on your machine. The restart across processes is tested on PostgreSQL only. A database that crashes or fails over in the middle of a save is not tested.

### G-11. With `exclusiveResume`, one caller at a time resumes a run

**Checked by test.** [`AgentGraphExclusiveResumeTests`][graph-tests]`.aSecondResumeWhileTheFirstIsRunningIsRefused`, `.ofSeveralSimultaneousResumesOneRunsTheNode`, `.aRunThatStoppedMidNodeIsInDoubtUntilTakenOver` and `.aCallerThatLostTheRunStopsBeforeTheNextNode`. Over the JDBC store, with one graph per caller as separate instances would have: [`ExclusiveResumeJdbcTests`][checkpoint-tests]`.ofSeveralInstancesResumingTheSameRunOneRunsTheNode`.

**Checked by test.** A run in doubt can also be settled with the result of the node: [`AgentGraphSettleTests`][graph-tests]`.theRunContinuesFromTheNextNodeWithTheSettledResult`, `.theSettledResultIsInTheNextCheckpoint`, `.theStatePolicyChecksTheSettledResult`, `.everyParallelBranchInDoubtNeedsADecision`, `.aNodeThatIsNotInDoubtCannotBeSettled` and `.settlingNeedsExclusiveResume`.

**Limit.** It is off by default: without `exclusiveResume(true)`, two `resume` calls for the same paused run each run the node, and a run that stopped in the middle of a node is rerun. The claim is atomic on the three built-in stores, and tested on H2, PostgreSQL, MySQL and Redis (`.ofSeveralInstancesResumingTheSameRunOneRunsTheNode` in the test classes of G-10). The JDBC store needs the `revision` column. On a custom store that does not override `saveIfUnchanged`, the check and the save are two steps: two callers arriving at the same instant can both get through. A caller that lost the run finishes the node it was executing before it finds out. The graph takes a settled result as given: it does not check that the side effect happened. The API is `@Experimental`.

### G-13. A tool held for approval does not run until it is approved

**Checked by test.** [`ToolApprovalTests`][squad-tests]`.aToolHeldForApprovalDoesNotRunAndEndsTheTurnWithAnInterrupt`, `.aGraphPausesOnTheToolAndResumesOnceItIsApproved`, `.aVerifierCanRefuseTheApprovalOfATool` and `.aStreamEndsWithTheSameInterrupt`.

**Limit.** It applies to a `ToolPolicy` that returns `requireApproval`, and to tools registered on the `ExecutorAgent`: see the limit of G-01. The approval is given for a tool name and lasts for the rest of the run, not for one call. On resume the node runs again from the start: a tool that already ran in the same turn runs a second time. The tests drive Spring AI's tool-calling manager with a scripted model, not a provider. The API is `@Experimental`.

### G-12. A parallel wave does not outlive the timeout of the run

**Checked by test.** [`AgentGraphCancellationTests`][graph-tests]`.aBranchStillRunningAtTheDeadlineIsCancelled`, `.aCancelledBranchDoesNotStartAnotherAttempt` and `.anInterruptedCallerStopsTheWaveOnce`.

**Limit.** Cancelling a branch interrupts its thread: a node that ignores the interruption, a blocking call that cannot be interrupted for instance, keeps running, and only its result is discarded. A node that runs alone stays on the thread of the caller and is not interrupted: the timeout is checked when it returns. A per-node timeout does not exist yet.

## Compatibility

**Checked by test.** The published modules are rebuilt and tested in CI against three lines:

| Spring AI | Spring Boot |
|---|---|
| 2.1.0 | 4.2 |
| 1.1.8 | 3.5 |
| 1.0.9 | 3.5 |

**Limit.** Each line is checked by recompiling the source against it. The published jars are compiled against Spring AI 2.1.0, the first line of the table, and a single jar has not been proven to run unchanged on the other two lines. The samples are only built on the baseline.

**Security fixes.** The last public releases of Spring Framework 6.2, Spring AI 1.0 and Spring AI 1.1 date from June 2026. The advisories published since then are fixed on those lines for commercial support only, and in the open on Spring Framework 7 and Spring AI 2. AF4J 1.0.x is built on the last line of the table, so a dependency scanner reports those advisories against it. AF4J 1.1.0 and later are built on the first line.

## The numbers behind this page

- More than 390 automated tests in the ten published modules, run on every build. Twenty of them start a database with Docker and are skipped where it is not available.
- The build fails under 80% line coverage, measured per module with JaCoCo. The playground and the samples are exempt.

## What the engine costs

Measured with JMH on one machine (Apple M2 Max, JDK 21), no model call, average time per operation:

| Operation | Time |
|---|---|
| Build a graph of ten nodes | 0.9 µs |
| Run five nodes in sequence | 2.8 µs |
| Run eight branches in parallel, with their join | 334 µs |
| Pause on an approval, then resume (in-memory store) | 1.6 µs |
| Encode a checkpoint of forty messages | 14 µs |
| Decode it | 31 µs |
| Save it on in-memory H2 | 21 µs |
| Load it from in-memory H2 | 32 µs |

A parallel wave costs more than a sequence because it starts a thread pool. To measure on your own machine: `mvn -pl agentflow4j-benchmarks -am package -DskipTests`, then `java -jar agentflow4j-benchmarks/target/benchmarks.jar`.

## What is not validated

- **Performance of an application.** The `agentflow4j-benchmarks` module measures what the engine and the checkpoint stores cost by themselves, with nodes that return at once: see the table below. It says nothing of the throughput of a real workflow, which the model calls dominate, and it is not run in CI: no build fails on a regression.
- **Database failures.** See G-10.
- **A production track record.** One real system builds on AF4J, the investigation agent of [secANTy](https://secanty.com), an application security platform. No production statistics are published.
- **Long waits and compensation.** Durable timers, compensation and waits that span days are not provided. A workflow engine is the right tool for those.
