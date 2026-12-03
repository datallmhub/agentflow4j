package io.github.datallmhub.agentflow4j.graph;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class InMemoryCheckpointStore implements CheckpointStore {

    private final ConcurrentMap<String, Checkpoint> store = new ConcurrentHashMap<>();

    @Override
    public void save(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        store.put(checkpoint.runId(), checkpoint);
    }

    @Override
    public Checkpoint saveIfUnchanged(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        return store.compute(checkpoint.runId(), (runId, stored) -> {
            if (stored == null || stored.revision() != checkpoint.revision()) {
                throw new CheckpointConflictException(runId, checkpoint.revision());
            }
            return checkpoint.withRevision(checkpoint.revision() + 1);
        });
    }

    @Override
    public Optional<Checkpoint> load(String runId) {
        return Optional.ofNullable(store.get(Objects.requireNonNull(runId, "runId")));
    }

    @Override
    public void delete(String runId) {
        store.remove(Objects.requireNonNull(runId, "runId"));
    }

    public int size() {
        return store.size();
    }
}
