package io.github.datallmhub.agentflow4j.graph;

import java.util.Optional;

import io.github.datallmhub.agentflow4j.core.Experimental;

public interface CheckpointStore {

    void save(Checkpoint checkpoint);

    Optional<Checkpoint> load(String runId);

    void delete(String runId);

    /**
     * Replaces the stored checkpoint of the run only if it is still at
     * {@link Checkpoint#revision()}, the revision the caller read, and returns
     * {@code checkpoint} at its new revision. A run whose checkpoint is gone
     * is a conflict too. This is what lets one caller out of several claim a
     * run.
     *
     * <p>The default compares and then saves in two steps, which is not
     * atomic: two callers arriving at the same instant can both get through.
     * {@link InMemoryCheckpointStore}, the JDBC store and the Redis store do
     * it atomically.
     * Either way the store has to keep {@link Checkpoint#revision()}: one
     * that drops it makes every later conditional save a conflict.
     *
     * @throws CheckpointConflictException when the stored checkpoint moved on
     *                                     or is no longer there
     */
    @Experimental
    default Checkpoint saveIfUnchanged(Checkpoint checkpoint) {
        Checkpoint stored = load(checkpoint.runId()).orElse(null);
        if (stored == null || stored.revision() != checkpoint.revision()) {
            throw new CheckpointConflictException(checkpoint.runId(), checkpoint.revision());
        }
        Checkpoint next = checkpoint.withRevision(checkpoint.revision() + 1);
        save(next);
        return next;
    }
}
