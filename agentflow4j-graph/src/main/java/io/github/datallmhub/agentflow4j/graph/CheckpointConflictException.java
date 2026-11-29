package io.github.datallmhub.agentflow4j.graph;

import io.github.datallmhub.agentflow4j.core.Experimental;

/**
 * Thrown by {@link CheckpointStore#saveIfUnchanged(Checkpoint)} when the
 * stored checkpoint of the run is no longer the one the caller read: another
 * caller resumed, advanced or removed the run in between.
 */
@Experimental
public final class CheckpointConflictException extends RuntimeException {

    private final String runId;
    private final long expectedRevision;

    public CheckpointConflictException(String runId, long expectedRevision) {
        super("Checkpoint of run '" + runId + "' changed since revision " + expectedRevision
                + " was read: another caller resumed or advanced this run");
        this.runId = runId;
        this.expectedRevision = expectedRevision;
    }

    public String runId() {
        return runId;
    }

    public long expectedRevision() {
        return expectedRevision;
    }
}
