package io.github.datallmhub.agentflow4j.checkpoint;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import io.github.datallmhub.agentflow4j.graph.Checkpoint;
import io.github.datallmhub.agentflow4j.graph.CheckpointConflictException;
import io.github.datallmhub.agentflow4j.graph.CheckpointStore;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.jspecify.annotations.Nullable;

/**
 * Redis-backed {@link CheckpointStore}. Each run is stored under
 * {@code keyPrefix + runId} as a single JSON string produced by the
 * {@link CheckpointCodec}. Save is a single {@code SET} (optionally with
 * TTL); load and delete are single-op too, so every write is atomic. The
 * conditional save runs as one script on the server, which is atomic as well.
 *
 * <p>Use the {@link #RedisCheckpointStore(RedisOperations, CheckpointCodec, String, Duration)}
 * constructor to set a TTL for automatic expiration; pass {@code null} (or use
 * the shorter constructor) to keep checkpoints indefinitely.
 */
public final class RedisCheckpointStore implements CheckpointStore {

    public static final String DEFAULT_KEY_PREFIX = "agent:checkpoint:";

    /**
     * Replaces the value only where it still carries the expected revision.
     * A payload written before revisions existed has none and counts as 0.
     * KEYS[1] the key, ARGV[1] the expected revision, ARGV[2] the new payload,
     * ARGV[3] the time to live in milliseconds or an empty string.
     */
    private static final RedisScript<Long> REPLACE_IF_REVISION = new DefaultRedisScript<>("""
            local current = redis.call('GET', KEYS[1])
            if not current then
              return 0
            end
            local revision = cjson.decode(current)['revision'] or 0
            if revision ~= tonumber(ARGV[1]) then
              return 0
            end
            if ARGV[3] == '' then
              redis.call('SET', KEYS[1], ARGV[2])
            else
              redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            end
            return 1
            """, Long.class);

    private final RedisOperations<String, String> redis;
    private final CheckpointCodec codec;
    private final String keyPrefix;
    @Nullable private final Duration ttl;

    public RedisCheckpointStore(RedisOperations<String, String> redis, CheckpointCodec codec) {
        this(redis, codec, DEFAULT_KEY_PREFIX, null);
    }

    public RedisCheckpointStore(RedisOperations<String, String> redis, CheckpointCodec codec,
                                String keyPrefix, @Nullable Duration ttl) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.keyPrefix = Objects.requireNonNull(keyPrefix, "keyPrefix");
        if (ttl != null && (ttl.isZero() || ttl.isNegative())) {
            throw new IllegalArgumentException("ttl must be positive when set, got " + ttl);
        }
        this.ttl = ttl;
    }

    @Override
    public void save(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        String key = key(checkpoint.runId());
        String payload = codec.encode(checkpoint);
        ValueOperations<String, String> ops = redis.opsForValue();
        if (ttl != null) {
            ops.set(key, payload, ttl);
        } else {
            ops.set(key, payload);
        }
    }

    @Override
    public Checkpoint saveIfUnchanged(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Checkpoint next = checkpoint.withRevision(checkpoint.revision() + 1);
        Long replaced = redis.execute(REPLACE_IF_REVISION, List.of(key(checkpoint.runId())),
                Long.toString(checkpoint.revision()), codec.encode(next),
                ttl == null ? "" : Long.toString(ttl.toMillis()));
        if (replaced == null || replaced != 1L) {
            throw new CheckpointConflictException(checkpoint.runId(), checkpoint.revision());
        }
        return next;
    }

    @Override
    public Optional<Checkpoint> load(String runId) {
        Objects.requireNonNull(runId, "runId");
        String payload = redis.opsForValue().get(key(runId));
        return payload == null ? Optional.empty() : Optional.of(codec.decode(payload));
    }

    @Override
    public void delete(String runId) {
        Objects.requireNonNull(runId, "runId");
        redis.delete(key(runId));
    }

    private String key(String runId) {
        return keyPrefix + runId;
    }
}
