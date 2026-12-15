/*
 * Unit tests for {@link RtmNativeStatefulCounterFunction} (stage 2 of the
 * rtm-native-shuffle pipeline).
 *
 * These tests run in-process (no Spark) and verify the counter-only
 * mapPartitions semantics on the wire format produced by Stage 1:
 *
 *   - decoded TimestampedRecord carries the original event timestamp,
 *     so AdvancedStateConsumer writes the correct latency-tracking
 *     timestamp at offset 24 of the emitted bytes,
 *   - per-key state survives across input tuples (one task, one iterator),
 *   - the consumer emits exactly once every {@code outputRate} matches,
 *   - end-to-end consistency with {@link RtmNativeMatcherCounterFunction}
 *     for the same matcher output (stage1 → stage2 must produce the same
 *     events the fused single-stage operator would, given identical input).
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer;
import com.dynatrace.research.shufflebench.consumer.State;
import com.dynatrace.research.shufflebench.consumer.StatefulConsumer;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.MatchingRule;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.RocksDBException;
import scala.Tuple2;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class RtmNativeStatefulCounterFunctionTest {

    private static TimestampedRecord rec(long ts, byte b) {
        byte[] data = new byte[16];
        for (int i = 0; i < data.length; i++) data[i] = b;
        return new TimestampedRecord(ts, data);
    }

    private static Tuple2<byte[], byte[]> wire(String matchKey, TimestampedRecord r) {
        return new Tuple2<>(
                matchKey.getBytes(StandardCharsets.UTF_8),
                RtmNativeMatcherFunction.encodeValue(r.getTimestamp(), r.getData()));
    }

    /** Stub matcher: every record fans out into the same fixed list of keys. */
    private static final class FixedKeyMatcher implements MatcherService<TimestampedRecord> {
        private final List<String> keys;
        FixedKeyMatcher(List<String> keys) { this.keys = keys; }
        @Override public void addMatchingRule(String id, MatchingRule rule) { }
        @Override public boolean removeMatchingRule(String id) { return false; }
        @Override
        public Collection<Map.Entry<String, TimestampedRecord>> match(TimestampedRecord r) {
            List<Map.Entry<String, TimestampedRecord>> out = new ArrayList<>(keys.size());
            for (String k : keys) out.add(new AbstractMap.SimpleEntry<>(k, r));
            return out;
        }
    }

    @Test
    void emitsExactlyOnceEveryOutputRateMatchesPerKey() {
        StatefulConsumer consumer = new AdvancedStateConsumer(
                "counter", /*outputRate*/ 4, /*stateSizeBytes*/ 32, false, 0L);
        Map<String, State> state = new HashMap<>();

        // 24 wire tuples (12 input records × 2 keys) → 6 emissions (3 per key).
        List<Tuple2<byte[], byte[]>> wire = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            TimestampedRecord r = rec(1_000_000L + i, (byte) i);
            wire.add(wire("k1", r));
            wire.add(wire("k2", r));
        }

        Iterator<Tuple2<String, byte[]>> out =
                RtmNativeStatefulCounterFunction.drainForTest(wire.iterator(), consumer, state);

        Map<String, AtomicInteger> emitsPerKey = new HashMap<>();
        int total = 0;
        while (out.hasNext()) {
            Tuple2<String, byte[]> e = out.next();
            emitsPerKey.computeIfAbsent(e._1, k -> new AtomicInteger()).incrementAndGet();
            total++;
        }
        assertThat(total).isEqualTo(6);
        assertThat(emitsPerKey.get("k1").get()).isEqualTo(3);
        assertThat(emitsPerKey.get("k2").get()).isEqualTo(3);
        assertThat(state.keySet()).containsExactlyInAnyOrder("k1", "k2");
    }

    @Test
    void noEmissionsBeforeOutputRateIsReached() {
        StatefulConsumer consumer = new AdvancedStateConsumer("c", 100, 32, false, 0L);
        Map<String, State> state = new HashMap<>();
        List<Tuple2<byte[], byte[]>> wire = new ArrayList<>();
        for (int i = 0; i < 99; i++) wire.add(wire("only", rec(i, (byte) (i & 0x7F))));
        Iterator<Tuple2<String, byte[]>> out =
                RtmNativeStatefulCounterFunction.drainForTest(wire.iterator(), consumer, state);
        assertThat(out.hasNext()).isFalse();
        assertThat(state).containsKey("only");
    }

    @Test
    void preservesOriginalTimestampAtOffset24OfEmittedValue() {
        // outputRate=1 → first match emits immediately. AdvancedStateConsumer
        // stores record.getTimestamp() at the end-timestamp slot (offset 24)
        // of the value bytes; the latency exporter reads exactly that offset.
        StatefulConsumer consumer = new AdvancedStateConsumer("c", 1, 32, false, 0L);
        Map<String, State> state = new HashMap<>();

        long originalTs = 0xAABBCCDDEEL;
        TimestampedRecord r = rec(originalTs, (byte) 7);
        Iterator<Tuple2<String, byte[]>> out =
                RtmNativeStatefulCounterFunction.drainForTest(
                        List.of(wire("k", r)).iterator(), consumer, state);

        assertThat(out.hasNext()).isTrue();
        Tuple2<String, byte[]> emitted = out.next();
        assertThat(emitted._1).isEqualTo("k");
        long endTs = ByteBuffer.wrap(emitted._2).getLong(3 * Long.BYTES);
        assertThat(endTs).isEqualTo(originalTs);
    }

    @Test
    void nullKeyOrValueInWireFormatIsSkipped() {
        // Defensive check: tombstones from compaction or producer quirks must
        // not crash the counter (would NPE in String / decode otherwise).
        StatefulConsumer consumer = new AdvancedStateConsumer("c", 1, 32, false, 0L);
        Map<String, State> state = new HashMap<>();
        List<Tuple2<byte[], byte[]>> wire = new ArrayList<>();
        wire.add(new Tuple2<>(null, new byte[24]));
        wire.add(new Tuple2<>("ok".getBytes(StandardCharsets.UTF_8), null));
        wire.add(wire("alive", rec(1L, (byte) 1)));

        Iterator<Tuple2<String, byte[]>> out =
                RtmNativeStatefulCounterFunction.drainForTest(wire.iterator(), consumer, state);
        int emitted = 0;
        while (out.hasNext()) { out.next(); emitted++; }
        assertThat(emitted).isEqualTo(1);
        assertThat(state.keySet()).containsExactly("alive");
    }

    @Test
    void stage1PlusStage2EquivalentToFusedSingleStage() {
        // Differential check: piping matcher → counter through the wire
        // format must produce the same per-key emit counts as the fused
        // RtmNativeMatcherCounterFunction on the same input.
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of("a", "b", "c"));
        List<TimestampedRecord> input = new ArrayList<>();
        for (int i = 0; i < 20; i++) input.add(rec(100L + i, (byte) i));

        // Fused reference.
        Map<String, State> fusedState = new HashMap<>();
        StatefulConsumer fusedConsumer = new AdvancedStateConsumer("c", 4, 32, false, 0L);
        Iterator<Tuple2<String, byte[]>> fused =
                RtmNativeMatcherCounterFunction.drainForTest(
                        input.iterator(), matcher, fusedConsumer, fusedState);
        Map<String, Integer> fusedCounts = countByKey(fused);

        // Two-stage native path: matcher then counter, glued by the wire format.
        Iterator<Tuple2<byte[], byte[]>> matched =
                RtmNativeMatcherFunction.drainForTest(input.iterator(), matcher);
        Map<String, State> twoStageState = new HashMap<>();
        StatefulConsumer twoStageConsumer = new AdvancedStateConsumer("c", 4, 32, false, 0L);
        Iterator<Tuple2<String, byte[]>> twoStage =
                RtmNativeStatefulCounterFunction.drainForTest(
                        matched, twoStageConsumer, twoStageState);
        Map<String, Integer> twoStageCounts = countByKey(twoStage);

        assertThat(twoStageCounts).isEqualTo(fusedCounts);
    }

    /**
     * §6.2 Golden equivalence: heap handle and RocksDB handle must produce
     * byte-identical output tuple sequences for the same input. Also guards the
     * §4.8 CountingIterator refactor — the heap arm's behaviour must be unchanged.
     */
    @Test
    void heapAndRocksDbHandleProduceIdenticalOutput(@TempDir Path localBase,
                                                    @TempDir Path durableBase)
            throws IOException, RocksDBException {
        List<Tuple2<byte[], byte[]>> wire = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            TimestampedRecord r = rec(100L + i, (byte) i);
            wire.add(wire("x", r));
            wire.add(wire("y", r));
        }

        // Heap handle (no-op snapshotter).
        Map<String, State> heapState = new HashMap<>();
        StatefulConsumer heapConsumer = new AdvancedStateConsumer("c", 4, 32, false, 0L);
        List<Tuple2<String, byte[]>> heapOut = drain(
                RtmNativeStatefulCounterFunction.drainForTest(
                        wire.iterator(), heapConsumer, heapState));

        // RocksDB handle with temp dirs (simulates a single RTM batch via commit on close).
        RtmNativeRocksDbConfig cfg = makeTestCfg(localBase, durableBase);
        RtmNativeRocksDbStateStore rocksStore = RtmNativeRocksDbStateStore.open(cfg, 0);
        RtmNativeStatefulCounterFunction.RocksDbStateHandle rocksHandle =
                new RtmNativeStatefulCounterFunction.RocksDbStateHandle(rocksStore);
        StatefulConsumer rocksConsumer = new AdvancedStateConsumer("c", 4, 32, false, 0L);
        List<Tuple2<String, byte[]>> rocksOut = drain(
                RtmNativeStatefulCounterFunction.drainForTest(
                        wire.iterator(), rocksConsumer, rocksHandle));
        rocksHandle.close();

        assertThat(rocksOut).hasSameSizeAs(heapOut);
        for (int i = 0; i < heapOut.size(); i++) {
            assertThat(rocksOut.get(i)._1)
                    .as("key mismatch at output index " + i)
                    .isEqualTo(heapOut.get(i)._1);
            assertThat(rocksOut.get(i)._2)
                    .as("value mismatch at output index " + i)
                    .isEqualTo(heapOut.get(i)._2);
        }
    }

    private static List<Tuple2<String, byte[]>> drain(Iterator<Tuple2<String, byte[]>> it) {
        List<Tuple2<String, byte[]>> out = new ArrayList<>();
        while (it.hasNext()) out.add(it.next());
        return out;
    }

    private static RtmNativeRocksDbConfig makeTestCfg(Path localBase, Path durableBase) {
        try {
            java.lang.reflect.Constructor<?> ctor =
                    RtmNativeRocksDbConfig.class.getDeclaredConstructor(
                            boolean.class, String.class, String.class, String.class,
                            boolean.class, int.class, int.class, int.class,
                            double.class, int.class, int.class, boolean.class, int.class);
            ctor.setAccessible(true);
            return (RtmNativeRocksDbConfig) ctor.newInstance(
                    true, localBase.toString(), durableBase.toString(), "test-run",
                    true, 10, 100, 32, 0.5, 8, 2, false, 5);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Map<String, Integer> countByKey(Iterator<Tuple2<String, byte[]>> it) {
        Map<String, Integer> counts = new HashMap<>();
        while (it.hasNext()) {
            String k = it.next()._1;
            counts.merge(k, 1, Integer::sum);
        }
        return counts;
    }
}


