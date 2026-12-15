/*
 * Unit tests for {@link RtmNativeStateSnapshotter}.
 *
 * The snapshotter is opt-in fault tolerance for the rtm-native operator.
 * These tests verify the round-trip end-to-end without booting Spark:
 *
 *   - NONE mode is a true no-op (no files, no overhead).
 *   - LOCAL_DISK mode persists stateByKey to disk and rehydrates it on a
 *     fresh instance with the same baseDir/partitionId.
 *   - The interval gate: if interval has not elapsed, no I/O happens.
 *   - The wired-in EmittingIterator triggers the snapshot inline.
 *
 * Why this matters for the paper:
 *   The whole point of the rtm-native variant is to stay inside the OSS
 *   Spark 4.1.1 RTM operator allowlist while still doing per-key state.
 *   Without snapshotting, the variant has weaker fault-tolerance than the
 *   other systems in the bench (Flink/KS/HZ), so we measure the overhead
 *   delta by toggling these env vars between executions.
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
import scala.Tuple2;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RtmNativeStateSnapshotterTest {

    private static TimestampedRecord rec(long ts, byte b) {
        byte[] data = new byte[16];
        for (int i = 0; i < data.length; i++) data[i] = b;
        return new TimestampedRecord(ts, data);
    }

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
    void noneModeWritesNothingToDisk(@TempDir Path tmp) throws Exception {
        RtmNativeStateSnapshotter s = new RtmNativeStateSnapshotter(
                RtmNativeStateSnapshotter.Mode.NONE, 1L, tmp.toString());
        Map<String, State> state = new HashMap<>();
        state.put("k", new State(new byte[]{1, 2, 3}));
        s.maybeSnapshot(state);
        // Even with a 1ms interval, NONE mode must not produce any files.
        try (var stream = Files.list(tmp)) {
            assertThat(stream.count()).isZero();
        }
    }

    @Test
    void localDiskRoundTripRehydratesStateOnFreshInstance(@TempDir Path tmp) {
        RtmNativeStateSnapshotter writer = new RtmNativeStateSnapshotter(
                RtmNativeStateSnapshotter.Mode.LOCAL_DISK, 1L, tmp.toString());

        Map<String, State> original = new HashMap<>();
        original.put("alpha", new State(new byte[]{1, 2, 3, 4}));
        original.put("beta",  new State(new byte[]{5, 6, 7, 8}));

        // Force the gate open.
        sleepMs(5);
        writer.maybeSnapshot(original);
        // maybeSnapshot is async — wait for the background writer to finish
        // serializing + fsyncing before asserting on the file.
        writer.waitForPendingWrites(5_000L);

        // Snapshot file should now exist for partition 0 (no Spark TaskContext
        // in unit tests → snapshotter falls back to partitionId=0).
        Path expected = tmp.resolve("partition-00000.snap");
        assertThat(Files.exists(expected)).isTrue();
        assertThat(expected.toFile().length()).isPositive();

        // Fresh snapshotter at the same baseDir hydrates an empty map.
        RtmNativeStateSnapshotter reader = new RtmNativeStateSnapshotter(
                RtmNativeStateSnapshotter.Mode.LOCAL_DISK, 60_000L, tmp.toString());
        Map<String, State> restored = new HashMap<>();
        reader.hydrateIfPresent(restored);

        assertThat(restored.keySet()).containsExactlyInAnyOrder("alpha", "beta");
        assertThat(restored.get("alpha").getData()).containsExactly(1, 2, 3, 4);
        assertThat(restored.get("beta").getData()).containsExactly(5, 6, 7, 8);
    }

    @Test
    void hydrateIsNoOpWhenNoSnapshotFileExists(@TempDir Path tmp) {
        RtmNativeStateSnapshotter s = new RtmNativeStateSnapshotter(
                RtmNativeStateSnapshotter.Mode.LOCAL_DISK, 60_000L, tmp.toString());
        Map<String, State> state = new HashMap<>();
        s.hydrateIfPresent(state);
        assertThat(state).isEmpty();
    }

    @Test
    void intervalGateSuppressesWritesWhenIntervalNotElapsed(@TempDir Path tmp) throws Exception {
        // Huge interval → snapshot must be suppressed even though mode is enabled.
        RtmNativeStateSnapshotter s = new RtmNativeStateSnapshotter(
                RtmNativeStateSnapshotter.Mode.LOCAL_DISK, 60_000L, tmp.toString());
        // Hydrate sets lastSnapshotMs to "now".
        s.hydrateIfPresent(new HashMap<>());
        Map<String, State> state = new HashMap<>();
        state.put("k", new State(new byte[]{0}));
        s.maybeSnapshot(state);
        try (var stream = Files.list(tmp)) {
            assertThat(stream.count()).isZero();
        }
    }

    @Test
    void snapshotNowBypassesIntervalGate(@TempDir Path tmp) throws Exception {
        RtmNativeStateSnapshotter s = new RtmNativeStateSnapshotter(
                RtmNativeStateSnapshotter.Mode.LOCAL_DISK, 60_000L, tmp.toString());
        s.hydrateIfPresent(new HashMap<>());
        Map<String, State> state = new HashMap<>();
        state.put("k", new State(new byte[]{9, 9, 9}));

        // Interval gate would block maybeSnapshot(), but forced flush must write.
        s.snapshotNow(state);

        Path expected = tmp.resolve("partition-00000.snap");
        assertThat(Files.exists(expected)).isTrue();
        assertThat(expected.toFile().length()).isPositive();
    }

    @Test
    void emittingIteratorTriggersSnapshotInline(@TempDir Path tmp) throws Exception {
        StatefulConsumer consumer = new AdvancedStateConsumer(
                "c", /*outputRate*/ 1, /*stateSizeBytes*/ 32,
                /*initCountRandom*/ false, /*initCountSeed*/ 0L);
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of("k"));
        Map<String, State> stateByKey = new HashMap<>();

        // Tiny interval so every record triggers a snapshot.
        RtmNativeStateSnapshotter snapshotter = new RtmNativeStateSnapshotter(
                RtmNativeStateSnapshotter.Mode.LOCAL_DISK, 1L, tmp.toString());

        Iterator<Tuple2<String, byte[]>> out = RtmNativeMatcherCounterFunction.drainForTest(
                List.of(rec(1, (byte) 1), rec(2, (byte) 2)).iterator(),
                matcher, consumer, stateByKey, snapshotter);

        // Drain.
        int emitted = 0;
        while (out.hasNext()) { out.next(); emitted++; }
        assertThat(emitted).isEqualTo(2);

        Path expected = tmp.resolve("partition-00000.snap");
        assertThat(Files.exists(expected)).isTrue();
    }

    @Test
    void emittingIteratorFlushesFinalSnapshotEvenWhenIntervalNotElapsed(@TempDir Path tmp) {
        StatefulConsumer consumer = new AdvancedStateConsumer(
                "c", 1, 32, false, 0L);
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of("k"));
        Map<String, State> stateByKey = new HashMap<>();

        // Long interval prevents periodic writes during the short test run.
        RtmNativeStateSnapshotter snapshotter = new RtmNativeStateSnapshotter(
                RtmNativeStateSnapshotter.Mode.LOCAL_DISK, 60_000L, tmp.toString());

        Iterator<Tuple2<String, byte[]>> out = RtmNativeMatcherCounterFunction.drainForTest(
                List.of(rec(1, (byte) 1), rec(2, (byte) 2)).iterator(),
                matcher, consumer, stateByKey, snapshotter);

        while (out.hasNext()) {
            out.next();
        }

        Path expected = tmp.resolve("partition-00000.snap");
        assertThat(Files.exists(expected)).isTrue();
        assertThat(expected.toFile().length()).isPositive();
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }
}
