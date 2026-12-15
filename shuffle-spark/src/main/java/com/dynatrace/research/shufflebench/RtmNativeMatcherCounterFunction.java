/*
 * RTM-native, shuffle-free, hand-rolled stateful operator.
 *
 * Why this exists:
 *   OSS Apache Spark 4.1.1 enforces an operator allowlist for Real-Time Mode
 *   (see {@code RealTimeModeAllowlist}). Keyed-stateful operators
 *   (transformWithState, flatMapGroupsWithState, mapGroupsWithState) and the
 *   shuffle/sort nodes that {@code groupByKey} introduces
 *   (ShuffleExchangeExec, SortExec, AppendColumnsWithObjectExec, etc.)
 *   are NOT on the allowlist, so the only way to do per-key state under RTM
 *   in OSS is to keep state in the JVM heap of the long-running RTM task and
 *   rely on Kafka's partitioning to keep records for the same key on the
 *   same task.
 *
 *   {@code MapPartitionsExec} (the operator that {@code Dataset#mapPartitions}
 *   lowers to) IS on the allowlist, so this function is RTM-eligible by
 *   construction.
 *
 * Lifecycle:
 *   - One instance of {@link RtmNativeMatcherCounterFunction} is shipped to
 *     every executor (it is Serializable; only its config fields are sent).
 *   - Each RTM task calls {@link #call(Iterator)} exactly once at the start
 *     of the query. The returned iterator is then drained for the entire
 *     lifetime of the task — there is no per-batch reset, so the
 *     {@code stateByKey} HashMap survives across records and across RTM
 *     epochs, which is exactly the behaviour we want.
 *   - State is lost on task restart (no Spark checkpointing). This is
 *     intentional: it is the price OSS RTM pays for sub-100 ms latency on
 *     stateful workloads, and it is documented in the paper as
 *     "at-least-once + state loss on failure".
 *
 * Co-partitioning contract:
 *   This is correct iff the producer keys records by the same field that
 *   {@link com.dynatrace.research.shufflebench.matcher.MatcherService#match}
 *   uses to derive its result keys. ShuffleBench's load generator already
 *   keys Kafka records on the value's id field, and the matcher emits
 *   composite keys scoped to that same id, so the contract holds.
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer;
import com.dynatrace.research.shufflebench.consumer.ConsumerResult;
import com.dynatrace.research.shufflebench.consumer.State;
import com.dynatrace.research.shufflebench.consumer.StatefulConsumer;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.SimpleMatcherService;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.apache.spark.api.java.function.MapPartitionsFunction;
import scala.Tuple2;

import java.io.Serializable;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Per-task hand-rolled stateful matcher+counter for use under
 * {@code Dataset#mapPartitions(MapPartitionsFunction, Encoder)} so the plan
 * stays inside the OSS Spark 4.1.1 Real-Time Mode allowlist.
 */
public final class RtmNativeMatcherCounterFunction
        implements MapPartitionsFunction<TimestampedRecord, Tuple2<String, byte[]>>, Serializable {

    private static final long serialVersionUID = 1L;

    /** Same seed the existing flatMap-matcher path uses; keeps results bit-identical. */
    private static final long MATCHER_SEED = 0x2e3fac4f58fc98b4L;

    // Driver-side configuration (must remain Serializable):
    private final Map<Double, Integer> selectivities;   // may be null
    private final double totalSelectivity;
    private final int numRules;
    private final double s;
    private final int outputRate;
    private final int stateSizeBytes;
    private final boolean initCountRandom;
    private final long initCountSeed;

    public RtmNativeMatcherCounterFunction(Map<Double, Integer> selectivities,
                                           double totalSelectivity,
                                           int numRules,
                                           double s,
                                           int outputRate,
                                           int stateSizeBytes,
                                           boolean initCountRandom,
                                           long initCountSeed) {
        this.selectivities = selectivities;
        this.totalSelectivity = totalSelectivity;
        this.numRules = numRules;
        this.s = s;
        this.outputRate = outputRate;
        this.stateSizeBytes = stateSizeBytes;
        this.initCountRandom = initCountRandom;
        this.initCountSeed = initCountSeed;
    }

    /**
     * Builds a streaming, pull-based iterator that does match + per-key count
     * + emit, all without any shuffle or framework state store. The returned
     * iterator does NOT materialise the input — it pulls one record at a
     * time and emits as soon as the consumer produces an event.
     *
     * If {@code SPARK_RTM_NATIVE_SNAPSHOT_MODE=local-disk} is set on the
     * driver, {@code stateByKey} is hydrated from the previous snapshot at
     * task start and re-snapshotted to local disk every
     * {@code SPARK_RTM_NATIVE_SNAPSHOT_INTERVAL_MS}. See
     * {@link RtmNativeStateSnapshotter} for failure semantics.
     */
    @Override
    public Iterator<Tuple2<String, byte[]>> call(Iterator<TimestampedRecord> input) {
        final MatcherService<TimestampedRecord> matcher = buildMatcher();
        final StatefulConsumer consumer = new AdvancedStateConsumer(
                "counter", outputRate, stateSizeBytes, initCountRandom, initCountSeed);
        final Map<String, State> stateByKey = new HashMap<>(1 << 16);
        final RtmNativeStateSnapshotter snapshotter = RtmNativeStateSnapshotter.fromEnv();
        snapshotter.hydrateIfPresent(stateByKey);
        return new EmittingIterator(input, matcher, consumer, stateByKey, snapshotter);
    }

    private MatcherService<TimestampedRecord> buildMatcher() {
        if (selectivities != null) {
            return SimpleMatcherService.createFromFrequencyMap(selectivities, MATCHER_SEED);
        }
        return SimpleMatcherService.createFromZipf(numRules, totalSelectivity, s, MATCHER_SEED);
    }

    /**
     * Visible-for-test factory: callers pass already-built matcher/consumer
     * so unit tests stay decoupled from the heavy {@code SimpleMatcherService}
     * construction (Zipf sampling, hash4j init, etc.). The production code
     * path uses {@link #call(Iterator)} which builds these internally.
     */
    static Iterator<Tuple2<String, byte[]>> drainForTest(
            Iterator<TimestampedRecord> input,
            MatcherService<TimestampedRecord> matcher,
            StatefulConsumer consumer,
            Map<String, State> stateByKey) {
        // Tests run with snapshot disabled by default to keep them hermetic.
        RtmNativeStateSnapshotter noopSnapshotter =
                new RtmNativeStateSnapshotter(
                        RtmNativeStateSnapshotter.Mode.NONE,
                        Long.MAX_VALUE,
                        "/tmp/spark/rtm-state-test");
        return new EmittingIterator(input, matcher, consumer, stateByKey, noopSnapshotter);
    }

    /**
     * Visible-for-test factory with an explicit snapshotter so the snapshot
     * round-trip (write → reload) can be exercised in unit tests without
     * spinning up a Spark session.
     */
    static Iterator<Tuple2<String, byte[]>> drainForTest(
            Iterator<TimestampedRecord> input,
            MatcherService<TimestampedRecord> matcher,
            StatefulConsumer consumer,
            Map<String, State> stateByKey,
            RtmNativeStateSnapshotter snapshotter) {
        return new EmittingIterator(input, matcher, consumer, stateByKey, snapshotter);
    }

    /**
     * Pull-based iterator. A single inbound record may produce 0..k matches,
     * and each match may or may not produce an event (depending on the
     * consumer's output-rate counter), so we use a small FIFO buffer for
     * the events of the current input record and only pull the next input
     * record when the buffer is empty. {@link #hasNext()} is idempotent so
     * Spark's iterator-style pull semantics work correctly.
     */
    static final class EmittingIterator implements Iterator<Tuple2<String, byte[]>> {

        private final Iterator<TimestampedRecord> input;
        private final MatcherService<TimestampedRecord> matcher;
        private final StatefulConsumer consumer;
        private final Map<String, State> stateByKey;
        private final RtmNativeStateSnapshotter snapshotter;
        private boolean finalSnapshotFlushed;

        private final Deque<Tuple2<String, byte[]>> pending = new ArrayDeque<>();

        EmittingIterator(Iterator<TimestampedRecord> input,
                         MatcherService<TimestampedRecord> matcher,
                         StatefulConsumer consumer,
                         Map<String, State> stateByKey,
                         RtmNativeStateSnapshotter snapshotter) {
            this.input = input;
            this.matcher = matcher;
            this.consumer = consumer;
            this.stateByKey = stateByKey;
            this.snapshotter = snapshotter;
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
            if (head == null) {
                throw new NoSuchElementException();
            }
            return head;
        }

        private void advance() {
            while (pending.isEmpty() && input.hasNext()) {
                TimestampedRecord rec = input.next();
                Collection<Map.Entry<String, TimestampedRecord>> matches = matcher.match(rec);
                for (Map.Entry<String, TimestampedRecord> match : matches) {
                    String key = match.getKey();
                    State current = stateByKey.get(key);
                    if (current == null) {
                        current = new State();
                    }
                    ConsumerResult result = consumer.accept(match.getValue(), current);
                    stateByKey.put(key, result.getState());
                    result.getEvent().ifPresent(ev ->
                            pending.add(new Tuple2<>(key, ev.getData())));
                }
                // Run after each input record (not after each emitted event)
                // so the snapshot frequency tracks ingestion rate, not output
                // rate. No-op when snapshotting is disabled.
                snapshotter.maybeSnapshot(stateByKey);
            }
            if (pending.isEmpty() && !input.hasNext() && !finalSnapshotFlushed) {
                // Ensure at least one persisted snapshot per task even when
                // task lifetimes are shorter than the periodic interval.
                snapshotter.snapshotNow(stateByKey);
                finalSnapshotFlushed = true;
            }
        }
    }
}
