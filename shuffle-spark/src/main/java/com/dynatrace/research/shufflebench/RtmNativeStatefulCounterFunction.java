/*
 * Stage 2 of the rtm-native-shuffle pipeline: stateful counter-only mapPartitions.
 *
 * Why this exists:
 *   See {@link RtmNativeMatcherFunction} for the design rationale. This stage
 *   consumes from the intermediate Kafka topic that Stage 1 produced, which
 *   IS keyed by matchKey, so per-key state can safely be maintained locally
 *   per task without any in-Spark shuffle (the Kafka layer performs the
 *   keyed repartitioning).
 *
 * Wire format consumed from the intermediate Kafka topic:
 *   key   = UTF-8(matchKey)
 *   value = [8 bytes BE long: original event timestamp][original record bytes]
 *
 *   The original event timestamp is decoded and used to build a
 *   {@link TimestampedRecord} with the SAME timestamp as the original ingest,
 *   so {@link com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer}
 *   writes the correct end-timestamp at offset 24 of the emitted value, and
 *   the latency exporter measures true end-to-end latency.
 *
 * Lifecycle and state durability:
 *   IMPORTANT: in OSS Spark 4.1.1 Real-Time Mode, the {@code mapPartitions}
 *   function's {@code call(Iterator)} is invoked repeatedly per logical
 *   micro-batch boundary, NOT once per task lifetime. To avoid re-hydrating
 *   the per-key state from PVC on every batch (which is the dominant
 *   latency cost — 50+ ms of PVC read per partition per batch), state is
 *   cached at the JVM level keyed by Spark partition id. Only the first
 *   batch that lands on a given executor JVM hydrates from disk; all
 *   subsequent batches reuse the in-memory map. The async snapshotter
 *   keeps writing this in-memory state back to durable storage every
 *   {@code SPARK_RTM_NATIVE_SNAPSHOT_INTERVAL_MS}. This matches the way
 *   Flink's TaskManager retains state across logical operator restarts.
 *
 * RTM compatibility:
 *   Pure {@code Dataset#mapPartitions} → {@code MapPartitionsExec}; on the
 *   OSS Spark 4.1.1 Real-Time Mode allowlist.
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer;
import com.dynatrace.research.shufflebench.consumer.ConsumerResult;
import com.dynatrace.research.shufflebench.consumer.State;
import com.dynatrace.research.shufflebench.consumer.StatefulConsumer;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.apache.spark.TaskContext;
import org.apache.spark.api.java.function.MapPartitionsFunction;
import org.apache.spark.sql.execution.streaming.state.NoPrefixKeyStateEncoderSpec;
import org.apache.spark.sql.execution.streaming.state.StateStore;
import org.apache.spark.sql.execution.streaming.state.StateStoreConf;
import org.apache.spark.sql.execution.streaming.state.StateStoreId;
import org.apache.spark.sql.execution.streaming.state.StateStoreProviderId;
import scala.Tuple2;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class RtmNativeStatefulCounterFunction
        implements MapPartitionsFunction<Tuple2<byte[], byte[]>, Tuple2<String, byte[]>>, Serializable {

    private static final long serialVersionUID = 1L;

    // Generated once on the driver when the function is constructed, then
    // serialized into every executor's copy of this closure. All partitions
    // in one Spark run share the same runId, which is used as a subdirectory
    // inside the EFS durable dir — isolating each container-start's RocksDB
    // state from previous runs whose version numbers would otherwise collide.
    private final String runId = java.util.UUID.randomUUID().toString().substring(0, 8);

    private final int outputRate;
    private final int stateSizeBytes;
    private final boolean initCountRandom;
    private final long initCountSeed;

    /** Backend value that routes state through Spark's own StateStore API. */
    static final String BACKEND_SPARK_STATESTORE = "spark-statestore";

    // spark-statestore backend only (null otherwise). Set on the driver, shipped in the closure.
    private final StateStoreConf storeConf;
    private final String stateCheckpointRoot;
    private final String queryRunId;   // full UUID, generated on the driver at construction
    private final String stateBackend;

    /** Legacy constructor (heap / rocksdb backends chosen from env on the executor). */
    public RtmNativeStatefulCounterFunction(int outputRate,
                                            int stateSizeBytes,
                                            boolean initCountRandom,
                                            long initCountSeed) {
        this(outputRate, stateSizeBytes, initCountRandom, initCountSeed, null, null, null);
    }

    public RtmNativeStatefulCounterFunction(int outputRate,
                                            int stateSizeBytes,
                                            boolean initCountRandom,
                                            long initCountSeed,
                                            StateStoreConf storeConf,
                                            String stateCheckpointRoot,
                                            String stateBackend) {
        this.outputRate = outputRate;
        this.stateSizeBytes = stateSizeBytes;
        this.initCountRandom = initCountRandom;
        this.initCountSeed = initCountSeed;
        this.storeConf = storeConf;
        this.stateCheckpointRoot = stateCheckpointRoot;
        this.stateBackend = stateBackend;
        this.queryRunId = java.util.UUID.randomUUID().toString();
    }

    private static volatile org.apache.hadoop.conf.Configuration hadoopConf;

    /** Lazily-created JVM-static Hadoop conf; state lives on a local POSIX path (EFS mount). */
    private static org.apache.hadoop.conf.Configuration hadoopConf() {
        org.apache.hadoop.conf.Configuration c = hadoopConf;
        if (c == null) {
            synchronized (RtmNativeStatefulCounterFunction.class) {
                c = hadoopConf;
                if (c == null) {
                    c = new org.apache.hadoop.conf.Configuration();
                    hadoopConf = c;
                }
            }
        }
        return c;
    }

    /**
     * Per-partition long-lived context cached at the JVM level. Holds the
     * state handle (heap or RocksDB) and the stateful consumer instance.
     * Created on the first batch that lands on a given executor and reused
     * across every subsequent batch for the same partition id.
     */
    private static final class PartitionContext {
        final RtmNativeStateHandle handle;
        final StatefulConsumer consumer;

        volatile long lastUsedNanos = System.nanoTime();

        PartitionContext(RtmNativeStateHandle handle, StatefulConsumer consumer) {
            this.handle = handle;
            this.consumer = consumer;
        }
    }

    /** JVM-static cache of per-partition contexts. Keyed by Spark partition id. */
    private static final ConcurrentHashMap<Integer, PartitionContext> CONTEXTS =
            new ConcurrentHashMap<>();

    /**
     * How long a partition context may sit untouched before it is closed.
     *
     * <p>This must stay well above the worst-case batch duration. Re-opening a context
     * costs a full hydrate — restoring the snapshot and replaying up to
     * minDeltasForSnapshot changelogs, measured at 10-16 s for ~200k keys of 8 KB.
     * A timeout near the batch duration is self-reinforcing: one eviction triggers a
     * 15 s hydrate, which blocks the executor long enough for the remaining partitions
     * to cross the threshold, so they are evicted and re-hydrated in turn and the
     * stage never returns to steady state. A 20 s timeout against 10-16 s batches sat
     * inside that failure mode and collapsed stage-2 throughput to ~6k rec/s against
     * the ~46k rec/s stage 1 produces.
     *
     * <p>Five minutes is far longer than any transient scheduling gap, so a partition
     * that briefly lands elsewhere still finds its context on return. A partition that
     * has genuinely migrated is reclaimed by the task-failure listener or when the
     * executor exits; holding 4 contexts meanwhile costs 4 x 80 MB of RocksDB arenas,
     * which the memory budget already accounts for.
     */
    private static final long IDLE_EVICT_NANOS = TimeUnit.MINUTES.toNanos(5);

    /** Close contexts whose partition has clearly moved elsewhere. */
    private static void evictIdleContexts(int keepPartitionId) {
        long now = System.nanoTime();
        for (Map.Entry<Integer, PartitionContext> e : CONTEXTS.entrySet()) {
            if (e.getKey() == keepPartitionId) continue;
            PartitionContext c = e.getValue();
            if (now - c.lastUsedNanos < IDLE_EVICT_NANOS) continue;
            if (CONTEXTS.remove(e.getKey(), c)) {
                System.out.println("RTM_ROCKSDB evict-idle-partition partition=" + e.getKey()
                        + " idle_sec=" + TimeUnit.NANOSECONDS.toSeconds(now - c.lastUsedNanos));
                try {
                    c.handle.close();
                } catch (Exception ex) {
                    System.err.println("RTM_ROCKSDB evict failed partition=" + e.getKey() + ": " + ex);
                }
            }
        }
    }

    @Override
    public Iterator<Tuple2<String, byte[]>> call(Iterator<Tuple2<byte[], byte[]>> input) {
        TaskContext tc;
        try {
            tc = TaskContext.get();
        } catch (Throwable t) {
            tc = null;
        }
        int partitionId = (tc == null) ? 0 : tc.partitionId();

        if (BACKEND_SPARK_STATESTORE.equals(stateBackend)) {
            return callWithSparkStateStore(input, tc, partitionId);
        }

        PartitionContext ctx = CONTEXTS.computeIfAbsent(partitionId, pid -> {
            RtmNativeRocksDbConfig rocksDbCfg = RtmNativeRocksDbConfig.fromEnv(runId);
            RtmNativeStateHandle handle;
            if (rocksDbCfg.enabled) {
                try {
                    RtmNativeRocksDbStateStore store = RtmNativeRocksDbStateStore.open(rocksDbCfg, pid);
                    handle = new RocksDbStateHandle(store);
                    System.out.println("RTM_ROCKSDB partition-context-created partition=" + pid);
                } catch (Exception e) {
                    throw new RuntimeException(
                            "Failed to open RocksDB store for partition " + pid, e);
                }
            } else {
                Map<String, State> stateByKey = new HashMap<>(1 << 16);
                RtmNativeStateSnapshotter snap = RtmNativeStateSnapshotter.fromEnv();
                snap.hydrateIfPresent(stateByKey);
                System.out.println("RTM_NATIVE_SNAPSHOT partition-context-created partition=" + pid
                        + " hydrated_keys=" + stateByKey.size());
                handle = new HeapStateHandle(stateByKey, snap);
            }
            StatefulConsumer consumer = new AdvancedStateConsumer(
                    "counter", outputRate, stateSizeBytes, initCountRandom, initCountSeed);
            return new PartitionContext(handle, consumer);
        });

        ctx.lastUsedNanos = System.nanoTime();
        evictIdleContexts(partitionId);

        // CONTEXTS is JVM-static and holds the partition's state for the life of the
        // query, so it must not keep a context whose task has died: when a task fails
        // the partition is rescheduled, often on another executor, and the handle left
        // here would pin its RocksDB arenas (native memory, invisible to -Xmx) until
        // the JVM exits. A few reschedules then OOM-kill the pod.
        if (tc != null) {
            final int pid = partitionId;
            tc.addTaskFailureListener((context, error) -> {
                PartitionContext dead = CONTEXTS.remove(pid);
                if (dead != null) dead.handle.close();
            });
        }

        return new CountingIterator(input, ctx.consumer, ctx.handle);
    }

    /**
     * State via Spark's StateStore API, versioned by the Spark batch id exactly as
     * StateStoreRDD does: batch B loads version B and commits B+1. A retried task or a
     * restarted driver therefore re-loads the version matching its offset range.
     * Deliberately does not use CONTEXTS: StateStore.loadedProviders + maintenance
     * already cache providers per executor and unload partitions that moved away.
     */
    private Iterator<Tuple2<String, byte[]>> callWithSparkStateStore(
            Iterator<Tuple2<byte[], byte[]>> input, TaskContext tc, int partitionId) {
        if (tc == null) {
            throw new IllegalStateException("spark-statestore backend requires a TaskContext");
        }
        String b = tc.getLocalProperty("streaming.sql.batchId");
        if (b == null) {
            throw new IllegalStateException(
                    "spark-statestore backend: local property streaming.sql.batchId is not set; "
                    + "refusing to fall back to an unversioned store");
        }
        long version = Long.parseLong(b);
        StateStoreProviderId pid = new StateStoreProviderId(
                new StateStoreId(stateCheckpointRoot, 0L, partitionId,
                        StateStoreId.DEFAULT_STORE_NAME()),
                java.util.UUID.fromString(queryRunId));
        StateStore store = org.apache.spark.sql.execution.streaming.state.StateStore$.MODULE$.get(pid,
                SparkStateStoreHandle.KEY_SCHEMA, SparkStateStoreHandle.VALUE_SCHEMA,
                new NoPrefixKeyStateEncoderSpec(SparkStateStoreHandle.KEY_SCHEMA),
                version, scala.Option.empty(), scala.Option.empty(), false,
                storeConf, hadoopConf(), false);
        SparkStateStoreHandle handle = new SparkStateStoreHandle(store, partitionId, version);
        // Mirrors Spark's operators: abort the store if the task ends without a commit.
        tc.addTaskCompletionListener(
                (org.apache.spark.util.TaskCompletionListener) ctx -> handle.close());
        StatefulConsumer consumer = new AdvancedStateConsumer(
                "counter", outputRate, stateSizeBytes, initCountRandom, initCountSeed);
        return new CountingIterator(input, consumer, handle);
    }

    // ── Heap state handle ────────────────────────────────────────────────────

    /** Wraps the existing HashMap + async snapshotter. Preserves today's behaviour exactly. */
    static final class HeapStateHandle implements RtmNativeStateHandle {
        private final Map<String, State> stateByKey;
        private final RtmNativeStateSnapshotter snapshotter;

        HeapStateHandle(Map<String, State> stateByKey, RtmNativeStateSnapshotter snapshotter) {
            this.stateByKey = stateByKey;
            this.snapshotter = snapshotter;
        }

        @Override public State get(String key) { return stateByKey.get(key); }
        @Override public void put(String key, State value) { stateByKey.put(key, value); }
        @Override public void onBatchBoundary() { /* no-op: snapshotter runs on its own timer */ }
        @Override public void onRecordProcessed() { snapshotter.maybeSnapshot(stateByKey); }
        @Override public void close() { snapshotter.shutdown(); }
    }

    // ── RocksDB state handle ─────────────────────────────────────────────────

    /** Wraps an embedded RocksDB state store. Commits synchronously at each batch boundary. */
    static final class RocksDbStateHandle implements RtmNativeStateHandle {
        private final RtmNativeRocksDbStateStore store;

        RocksDbStateHandle(RtmNativeRocksDbStateStore store) { this.store = store; }

        @Override
        public State get(String key) {
            byte[] raw = store.get(key);
            return (raw == null) ? null : new State(raw);
        }

        @Override
        public void put(String key, State value) {
            store.put(key, value.getData());
        }

        @Override
        public void onBatchBoundary() {
            try {
                store.commit();
            } catch (Exception e) {
                throw new RuntimeException("RTM_ROCKSDB commit failed", e);
            }
        }

        @Override public void onRecordProcessed() { /* no-op */ }

        @Override
        public void close() {
            store.close();
        }
    }

    // ── Visible-for-test factories ────────────────────────────────────────────

    /**
     * Visible-for-test factory: callers pass an already-built consumer and a
     * snapshotter so unit tests stay decoupled from Spark and from real I/O.
     */
    static Iterator<Tuple2<String, byte[]>> drainForTest(
            Iterator<Tuple2<byte[], byte[]>> input,
            StatefulConsumer consumer,
            Map<String, State> stateByKey,
            RtmNativeStateSnapshotter snapshotter) {
        return new CountingIterator(input, consumer, new HeapStateHandle(stateByKey, snapshotter));
    }

    /**
     * Visible-for-test factory with a no-op snapshotter. Convenient for tests
     * that only care about output semantics, not about snapshot I/O.
     */
    static Iterator<Tuple2<String, byte[]>> drainForTest(
            Iterator<Tuple2<byte[], byte[]>> input,
            StatefulConsumer consumer,
            Map<String, State> stateByKey) {
        RtmNativeStateSnapshotter noop = new RtmNativeStateSnapshotter(
                RtmNativeStateSnapshotter.Mode.NONE, Long.MAX_VALUE, "/tmp/spark/rtm-state-test");
        return new CountingIterator(input, consumer, new HeapStateHandle(stateByKey, noop));
    }

    /**
     * Visible-for-test factory that accepts a pre-built handle directly.
     * Used by golden-equivalence tests that wire in a RocksDB handle.
     */
    static Iterator<Tuple2<String, byte[]>> drainForTest(
            Iterator<Tuple2<byte[], byte[]>> input,
            StatefulConsumer consumer,
            RtmNativeStateHandle handle) {
        return new CountingIterator(input, consumer, handle);
    }

    /** Visible-for-test: clear the JVM-static partition cache between tests. */
    static void clearPartitionCacheForTest() {
        CONTEXTS.clear();
    }

    // ── CountingIterator ─────────────────────────────────────────────────────

    static final class CountingIterator implements Iterator<Tuple2<String, byte[]>> {

        private final Iterator<Tuple2<byte[], byte[]>> input;
        private final StatefulConsumer consumer;
        private final RtmNativeStateHandle handle;
        private final Deque<Tuple2<String, byte[]>> pending = new ArrayDeque<>();
        private boolean batchBoundaryCalled = false;

        CountingIterator(Iterator<Tuple2<byte[], byte[]>> input,
                         StatefulConsumer consumer,
                         RtmNativeStateHandle handle) {
            this.input = input;
            this.consumer = consumer;
            this.handle = handle;
        }

        @Override
        public boolean hasNext() {
            advance();
            return !pending.isEmpty();
        }

        @Override
        public Tuple2<String, byte[]> next() {
            advance();
            Tuple2<String, byte[]> head = pending.pollFirst();
            if (head == null) throw new NoSuchElementException();
            return head;
        }

        private void advance() {
            while (pending.isEmpty() && input.hasNext()) {
                Tuple2<byte[], byte[]> in = input.next();
                if (in._1 == null || in._2 == null) {
                    // Defensive: tombstones / nulls produced by upstream stages
                    // would otherwise NPE in String/decode below. Skip them.
                    continue;
                }
                String matchKey = new String(in._1, StandardCharsets.UTF_8);
                long ts = RtmNativeMatcherFunction.decodeTimestamp(in._2);
                byte[] data = RtmNativeMatcherFunction.decodeData(in._2);
                TimestampedRecord record = new TimestampedRecord(ts, data);

                State current = handle.get(matchKey);
                if (current == null) {
                    current = new State();
                }
                ConsumerResult result = consumer.accept(record, current);
                handle.put(matchKey, result.getState());
                result.getEvent().ifPresent(ev ->
                        pending.add(new Tuple2<>(matchKey, ev.getData())));

                handle.onRecordProcessed();
            }
            // Call onBatchBoundary exactly once when the input is exhausted and
            // the pending queue is empty — i.e. at the RTM coordination boundary.
            // For the heap handle this is a no-op, so the heap arm's measured
            // behaviour is unchanged. For the RocksDB handle this commits the
            // write batch and the changelog, matching Spark's synchronous commit.
            if (!batchBoundaryCalled && !input.hasNext() && pending.isEmpty()) {
                batchBoundaryCalled = true;
                handle.onBatchBoundary();
            }
        }
    }
}
