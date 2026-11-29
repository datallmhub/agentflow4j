package io.github.datallmhub.agentflow4j.graph;

/**
 * Writes the checkpoints of a run. With {@code exclusiveResume} every write
 * after the first is conditional on the revision the run last read, which is
 * how a caller finds out that another one took the run over.
 */
final class CheckpointCoordinator {

    private final boolean exclusiveResume;
    private final ListenerDispatcher dispatcher;

    CheckpointCoordinator(boolean exclusiveResume, ListenerDispatcher dispatcher) {
        this.exclusiveResume = exclusiveResume;
        this.dispatcher = dispatcher;
    }

    void delete(CheckpointStore store, String runId, long revision) {
        if (exclusiveResume) {
            // The checkpoint of a run in exclusive mode is there for as long as
            // the run lasts: gone, or at another revision, means another caller has it.
            Checkpoint stored = store.load(runId).orElse(null);
            if (stored == null || stored.revision() != revision) {
                throw new CheckpointConflictException(runId, revision);
            }
        }
        store.delete(runId);
    }

    /**
     * The first checkpoint of a run. In exclusive mode a run id that already
     * has one is refused: starting over would hide a run that is paused, still
     * executing, or in doubt.
     */
    Checkpoint start(CheckpointStore store, Checkpoint checkpoint) {
        if (!exclusiveResume) {
            return save(store, checkpoint);
        }
        if (store.load(checkpoint.runId()).isPresent()) {
            throw new IllegalStateException("Run '" + checkpoint.runId() + "' already has a checkpoint:"
                    + " resume it, or delete it from the store before starting it again");
        }
        Checkpoint first = checkpoint.withRevision(1L);
        store.save(first);
        dispatcher.notifyCheckpoint(first);
        return first;
    }

    Checkpoint save(CheckpointStore store, Checkpoint checkpoint) {
        Checkpoint saved = checkpoint;
        if (exclusiveResume) {
            saved = store.saveIfUnchanged(checkpoint);
        }
        else {
            store.save(checkpoint);
        }
        dispatcher.notifyCheckpoint(saved);
        return saved;
    }
}
