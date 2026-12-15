/*
 * Unit tests for {@link RtmNativeMatcherFunction} (stage 1 of the
 * rtm-native-shuffle pipeline).
 *
 * These tests run in-process (no Spark) and verify the matcher-only
 * mapPartitions semantics:
 *
 *   - one inbound record produces one Kafka tuple per match,
 *   - the Kafka key carries UTF-8(matchKey),
 *   - the Kafka value carries [8 bytes BE long timestamp][record bytes],
 *   - encode/decode round-trips correctly so the downstream stateful
 *     counter (stage 2) sees the same TimestampedRecord as the original.
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.MatchingRule;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.junit.jupiter.api.Test;
import scala.Tuple2;

import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RtmNativeMatcherFunctionTest {

    private static TimestampedRecord rec(long ts, byte b) {
        byte[] data = new byte[16];
        for (int i = 0; i < data.length; i++) data[i] = b;
        return new TimestampedRecord(ts, data);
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
    void emitsOneTuplePerMatchWithUtf8KeyAndTimestampPrefixedValue() {
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of("k1", "k2"));
        TimestampedRecord r = rec(1234567890L, (byte) 42);

        Iterator<Tuple2<byte[], byte[]>> out =
                RtmNativeMatcherFunction.drainForTest(List.of(r).iterator(), matcher);

        List<Tuple2<byte[], byte[]>> emitted = new ArrayList<>();
        while (out.hasNext()) emitted.add(out.next());

        assertThat(emitted).hasSize(2);

        List<String> keys = new ArrayList<>();
        for (Tuple2<byte[], byte[]> t : emitted) {
            keys.add(new String(t._1, StandardCharsets.UTF_8));
            // value layout: 8-byte timestamp + original data
            assertThat(t._2.length).isEqualTo(Long.BYTES + r.getData().length);
            assertThat(RtmNativeMatcherFunction.decodeTimestamp(t._2)).isEqualTo(1234567890L);
            assertThat(RtmNativeMatcherFunction.decodeData(t._2)).isEqualTo(r.getData());
        }
        assertThat(keys).containsExactlyInAnyOrder("k1", "k2");
    }

    @Test
    void recordsWithZeroMatchesProduceNoOutput() {
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of()); // empty
        Iterator<Tuple2<byte[], byte[]>> out =
                RtmNativeMatcherFunction.drainForTest(
                        List.of(rec(1, (byte) 1), rec(2, (byte) 2)).iterator(), matcher);
        assertThat(out.hasNext()).isFalse();
    }

    @Test
    void multipleInputRecordsAreStreamedNotMaterialised() {
        // 3 input records × 2 matches each = 6 emitted tuples; hasNext idempotent.
        FixedKeyMatcher matcher = new FixedKeyMatcher(List.of("a", "b"));
        Iterator<Tuple2<byte[], byte[]>> out =
                RtmNativeMatcherFunction.drainForTest(
                        List.of(rec(10, (byte) 1), rec(20, (byte) 2), rec(30, (byte) 3)).iterator(),
                        matcher);

        int emitted = 0;
        while (out.hasNext()) {
            // call hasNext twice to verify idempotence
            assertThat(out.hasNext()).isTrue();
            out.next();
            emitted++;
        }
        assertThat(emitted).isEqualTo(6);
    }

    @Test
    void encodeAndDecodeRoundTripPreserveTimestampAndData() {
        byte[] data = new byte[]{1, 2, 3, 4, 5};
        long ts = 0xCAFEBABEL;
        byte[] encoded = RtmNativeMatcherFunction.encodeValue(ts, data);
        assertThat(RtmNativeMatcherFunction.decodeTimestamp(encoded)).isEqualTo(ts);
        assertThat(RtmNativeMatcherFunction.decodeData(encoded)).isEqualTo(data);
    }
}

