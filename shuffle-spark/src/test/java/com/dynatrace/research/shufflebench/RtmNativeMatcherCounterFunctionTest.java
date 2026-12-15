/*
 * Unit tests for {@link RtmNativeMatcherCounterFunction}.
 *
 * The function is the OSS-RTM-eligible replacement for the
 * groupByKey + transformWithState pipeline. These tests drive it in-process
 * (no Spark) to verify the per-key state semantics:
 *
 *   - state survives across input records (same task, same iterator),
 *   - the {@link com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer}
 *     emits exactly once every {@code outputRate} matches per match-key,
 *   - records that produce zero matches don't emit anything,
 *   - records that produce multiple matches stream all events without
 *     materialising the full input first.
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer;
import com.dynatrace.research.shufflebench.consumer.State;
import com.dynatrace.research.shufflebench.consumer.StatefulConsumer;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.MatchingRule;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.junit.jupiter.api.Test;
import scala.Tuple2;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RtmNativeMatcherCounterFunctionTest {

    private static TimestampedRecord rec(long ts, byte b) {
        // 16-byte record with stable header so AdvancedStateConsumer's hash
        // and the 8-byte sum read are well-defined across records.
        byte[] data = new byte[16];
        for (int i = 0; i < data.length; i++) {
            data[i] = b;
        }
        return new TimestampedRecord(ts, data);
    }

    /**
     * A stub matcher that maps every input record to a fixed list of result
     * keys, so the test controls exactly how many matches each record yields.
     */
    private static final class FixedKeyMatcher implements MatcherService<TimestampedRecord> {
        private final List<String> keys;

        FixedKeyMatcher(List<String> keys) {
            this.keys = keys;
        }

        @Override
        public void addMatchingRule(String id, MatchingRule rule) { /* unused */ }

        @Override
        public boolean removeMatchingRule(String id) {
            return false;
        }

        @Override
        public Collection<Map.Entry<String, TimestampedRecord>> match(TimestampedRecord r) {
            List<Map.Entry<String, TimestampedRecord>> out = new ArrayList<>(keys.size());
            for (String k : keys) {
                out.add(new AbstractMap.SimpleEntry<>(k, r));
            }
            return out;
        }
    }

    @Test
    void emitsExactlyOnceEveryOutputRateMatchesPerKey() {
        // outputRate=4, fixed init count → first emission on the 4th match
        // for each key, then every 4th thereafter.
        StatefulConsumer consumer = new AdvancedStateConsumer(
                "counter", /*outputRate*/ 4, /*stateSizeBytes*/ 32,
                /*initCountRandom*/ false, /*initCountSeed*/ 0L);
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of("k1", "k2"));
        Map<String, State> state = new HashMap<>();

        // 12 input records → 24 matches total → 6 emissions total (3 per key).
        List<TimestampedRecord> input = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            input.add(rec(1_000_000L + i, (byte) i));
        }

        Iterator<Tuple2<String, byte[]>> out = RtmNativeMatcherCounterFunction.drainForTest(
                input.iterator(), matcher, consumer, state);

        Map<String, AtomicInteger> emitsPerKey = new HashMap<>();
        int total = 0;
        while (out.hasNext()) {
            Tuple2<String, byte[]> e = out.next();
            emitsPerKey.computeIfAbsent(e._1, k -> new AtomicInteger()).incrementAndGet();
            total++;
        }

        assertThat(total).isEqualTo(6);
        assertThat(emitsPerKey).hasSize(2);
        assertThat(emitsPerKey.get("k1").get()).isEqualTo(3);
        assertThat(emitsPerKey.get("k2").get()).isEqualTo(3);
        // State must be retained per match-key (one State entry per emitted key).
        assertThat(state.keySet()).containsExactlyInAnyOrder("k1", "k2");
    }

    @Test
    void noEmissionsBeforeOutputRateIsReached() {
        StatefulConsumer consumer = new AdvancedStateConsumer(
                "counter", /*outputRate*/ 100, 32, false, 0L);
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of("only"));
        Map<String, State> state = new HashMap<>();

        // 99 records, each producing exactly 1 match → still below threshold.
        List<TimestampedRecord> input = new ArrayList<>();
        for (int i = 0; i < 99; i++) {
            input.add(rec(i, (byte) (i & 0x7F)));
        }
        Iterator<Tuple2<String, byte[]>> out = RtmNativeMatcherCounterFunction.drainForTest(
                input.iterator(), matcher, consumer, state);

        assertThat(out.hasNext()).isFalse();
        // State is non-null for the seen key after the first record.
        assertThat(state).containsKey("only");
    }

    @Test
    void recordsWithZeroMatchesProduceNoOutputAndNoState() {
        StatefulConsumer consumer = new AdvancedStateConsumer(
                "counter", 1, 32, false, 0L);
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of()); // no matches ever
        Map<String, State> state = new HashMap<>();

        List<TimestampedRecord> input = List.of(rec(1, (byte) 1), rec(2, (byte) 2));
        Iterator<Tuple2<String, byte[]>> out = RtmNativeMatcherCounterFunction.drainForTest(
                input.iterator(), matcher, consumer, state);

        assertThat(out.hasNext()).isFalse();
        assertThat(state).isEmpty();
    }

    @Test
    void multipleMatchesPerRecordAreStreamed() {
        // outputRate=1 → every match emits.
        StatefulConsumer consumer = new AdvancedStateConsumer("c", 1, 32, false, 0L);
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of("a", "b", "c"));
        Map<String, State> state = new HashMap<>();

        // Single inbound record → 3 matches → 3 events emitted on first 3 next() calls.
        Iterator<Tuple2<String, byte[]>> out = RtmNativeMatcherCounterFunction.drainForTest(
                List.of(rec(0, (byte) 0)).iterator(), matcher, consumer, state);

        // The iterator is pull-based: hasNext is idempotent.
        assertThat(out.hasNext()).isTrue();
        assertThat(out.hasNext()).isTrue();
        Tuple2<String, byte[]> first = out.next();
        Tuple2<String, byte[]> second = out.next();
        Tuple2<String, byte[]> third = out.next();
        List<String> keys = new ArrayList<>(List.of(first._1, second._1, third._1));
        assertThat(keys).containsExactlyInAnyOrder("a", "b", "c");

        assertThat(out.hasNext()).isFalse();
        assertThatThrownBy(out::next).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void stateSurvivesAcrossRecordsForSameKey() {
        // outputRate=2 → first emission on the 2nd match, second on the 4th.
        StatefulConsumer consumer = new AdvancedStateConsumer("c", 2, 32, false, 0L);
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of("k"));
        Map<String, State> state = new HashMap<>();

        Iterator<Tuple2<String, byte[]>> out = RtmNativeMatcherCounterFunction.drainForTest(
                List.of(
                        rec(1, (byte) 1),  // match 1 → no emit
                        rec(2, (byte) 2),  // match 2 → emit
                        rec(3, (byte) 3),  // match 3 → no emit
                        rec(4, (byte) 4)   // match 4 → emit
                ).iterator(), matcher, consumer, state);

        int emitted = 0;
        while (out.hasNext()) {
            out.next();
            emitted++;
        }
        assertThat(emitted).isEqualTo(2);
    }
}

